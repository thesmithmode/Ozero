package ru.ozero.desktop.engines.fptn

import java.nio.file.Files
import java.nio.file.Path
import java.util.Comparator
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeUnit

/** Owns each pre-TUN child until it is transferred or completely retired. */
internal class FptnPreflightOwner(
    private val removeWorkspace: (Path) -> Unit = { path ->
        if (Files.exists(path)) {
            Files.walk(path).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    },
    private val terminate: (Process) -> Unit = { child ->
        if (child.isAlive) {
            child.destroyForcibly()
            check(child.waitFor(10, TimeUnit.SECONDS) || !child.isAlive) { "FPTN preflight did not stop" }
        }
    },
) {
    private data class Entry(var child: Process? = null, var launching: Boolean = false)

    private val entries = linkedMapOf<Path, Entry>()
    private var cancelled = false

    @Synchronized fun reset() {
        check(entries.isEmpty()) { "FPTN preflight cleanup is pending" }
        cancelled = false
    }

    fun launch(workspace: Path, start: () -> Process): Process {
        synchronized(this) {
            check(!entries.containsKey(workspace))
            entries[workspace] = Entry()
            if (cancelled) throw CancellationException("FPTN startup cancelled")
            entries.getValue(workspace).launching = true
        }
        val child = try {
            start()
        } catch (error: Throwable) {
            synchronized(this) { entries.getValue(workspace).launching = false }
            throw error
        }
        synchronized(this) {
            val entry = entries.getValue(workspace)
            entry.child = child
            entry.launching = false
            if (cancelled) {
                runCatching { if (child.isAlive) child.destroyForcibly() }
                throw CancellationException("FPTN startup cancelled")
            }
            return child
        }
    }

    @Synchronized fun transfer(process: Process) {
        if (cancelled) throw CancellationException("FPTN startup cancelled")
        val entry = entries.entries.firstOrNull { it.value.child === process }
            ?: error("FPTN preflight is not owned")
        entries.remove(entry.key)
    }

    @Synchronized fun cancel() {
        cancelled = true
        entries.values.mapNotNull { it.child }.forEach { child ->
            // Failure stays owned and is reported by retire/retireAll.
            runCatching { if (child.isAlive) child.destroyForcibly() }
        }
    }

    @Synchronized fun hasPending(): Boolean = entries.isNotEmpty()

    @Synchronized fun retire(workspace: Path) {
        if (!entries.containsKey(workspace)) return
        val entry = entries.getValue(workspace)
        check(!entry.launching) { "FPTN preflight launch is still in progress" }
        entry.child?.let(terminate)
        removeWorkspace(workspace)
        entries.remove(workspace)
    }

    @Synchronized fun retireAll() = retireExcept(null)

    @Synchronized fun retireExcept(winner: Process?) {
        var failure: Throwable? = null
        entries.filterValues { it.child !== winner || winner == null }.keys.toList().forEach { path ->
            try {
                retire(path)
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure?.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }
}
