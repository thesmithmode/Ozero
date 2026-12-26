package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit

internal enum class WindowsDirectClassifierState(val wireCode: Int) {
    PREPARING(1),
    READY(2),
    REGISTERING(3),
    REGISTERED(4),
    FAILED(5),
}

/** One classifier runtime per broker owner; failed cleanup always retains the lease for retry. */
internal class WindowsDirectClassifierRegistry(
    private val stage: (WindowsPipeCaller, UUID) -> WindowsStagedClassifierRuntime,
    private val register: (WindowsPipeCaller, Long, Path) -> WindowsDirectClassifierIdentity.Ticket,
    private val recordFailure: (String, Throwable) -> Unit = { _, _ -> },
    private val runtimeInUse: (Path) -> Boolean = ::classifierRuntimeInUse,
) {
    private class Entry(val caller: WindowsPipeCaller, val id: UUID) {
        var worker: Thread? = null
        var runtime: WindowsStagedClassifierRuntime? = null
        var cleanup: AutoCloseable? = null
        var pendingProcess: AutoCloseable? = null
        var ticket: WindowsDirectClassifierIdentity.Ticket? = null
        var state = WindowsDirectClassifierState.PREPARING
        var retiring = false
        var closing = false
        var terminateOnClose = false
    }

    private var current: Entry? = null

    @Synchronized
    fun requireCompatibleOwner(caller: WindowsPipeCaller) {
        val entry = current ?: return
        require(entry.caller == caller && !entry.retiring) { "Classifier runtime belongs to another owner" }
    }

    @Synchronized
    fun requireNoActiveClassifier() {
        check(current == null) { "A classifier runtime is still owned" }
    }

    @Synchronized
    fun prepare(caller: WindowsPipeCaller, id: UUID) {
        caller.requireInteractiveLocal()
        check(current == null) { "A classifier runtime is already owned" }
        val entry = Entry(caller, id)
        current = entry
        val worker = Thread({ stageEntry(entry) }, "ozero-windows-classifier-stage").apply { isDaemon = true }
        entry.worker = worker
        try {
            worker.start()
        } catch (failure: Throwable) {
            current = null
            throw failure
        }
    }

    private fun stageEntry(entry: Entry) {
        try {
            val runtime = stage(entry.caller, entry.id)
            synchronized(this) {
                entry.runtime = runtime
                entry.cleanup = runtime
                entry.state = WindowsDirectClassifierState.READY
            }
        } catch (failure: Throwable) {
            reportFailure("CLASSIFIER_STAGE", failure)
            synchronized(this) {
                entry.cleanup = (failure as? WindowsDirectRuntimeStartFailure)?.retained
                entry.state = WindowsDirectClassifierState.FAILED
            }
        }
    }

    @Synchronized
    fun state(caller: WindowsPipeCaller, id: UUID): WindowsDirectClassifierState {
        val entry = requireOwner(caller, id)
        check(!entry.retiring) { "Classifier runtime is retiring" }
        return entry.state
    }

    @Synchronized
    fun register(caller: WindowsPipeCaller, id: UUID, childPid: Long) {
        val entry = requireOwner(caller, id)
        check(!entry.retiring && entry.state == WindowsDirectClassifierState.READY) {
            "Classifier runtime is not ready for registration"
        }
        val runtime = checkNotNull(entry.runtime)
        entry.state = WindowsDirectClassifierState.REGISTERING
        val worker = Thread({ registerEntry(entry, childPid, runtime.executable) }, "ozero-windows-classifier-check")
            .apply { isDaemon = true }
        entry.worker = worker
        try {
            worker.start()
        } catch (failure: Throwable) {
            entry.state = WindowsDirectClassifierState.FAILED
            throw failure
        }
    }

    private fun registerEntry(entry: Entry, childPid: Long, executable: Path) {
        val result = runCatching { register(entry.caller, childPid, executable) }
        result.onFailure { reportFailure("CLASSIFIER_REGISTER", it) }
        synchronized(this) {
            result.onSuccess {
                entry.ticket = it
                entry.state = WindowsDirectClassifierState.REGISTERED
            }
                .onFailure {
                    entry.pendingProcess = (it as? WindowsDirectProcessCleanupFailure)?.retained
                    entry.state = WindowsDirectClassifierState.FAILED
                }
        }
    }

    private fun reportFailure(category: String, failure: Throwable) {
        // Only trusted source locations belong in the service diagnostic artifact.
        // Keep diagnostic I/O outside the registry lock and preserve cleanup on journal errors.
        runCatching {
            val frames = generateSequence(failure) { it.cause }.take(8)
                .flatMap { it.stackTrace.asSequence() }
                .filter { it.className.startsWith("ru.ozero.desktop.") }
                .take(24)
            val diagnostic = IllegalStateException(category)
            diagnostic.stackTrace = frames.toList().toTypedArray()
            recordFailure(category, diagnostic)
        }
    }

    fun authorize(
        caller: WindowsPipeCaller,
        id: UUID,
        uiPort: Int,
        childPort: Int,
        udpPort: Int?,
        continuing: Boolean = false,
    ): Boolean {
        val entry: Entry
        val ticket: WindowsDirectClassifierIdentity.Ticket
        synchronized(this) {
            entry = requireOwner(caller, id)
            if (entry.retiring || entry.state != WindowsDirectClassifierState.REGISTERED) return false
            ticket = entry.ticket ?: return false
        }
        val authorized = if (udpPort == null) {
            ticket.authorize(caller, uiPort, childPort, continuing)
        } else {
            ticket.authorizeDatagram(caller, uiPort, childPort, udpPort)
        }
        return authorized &&
            synchronized(this) { current === entry && !entry.retiring && entry.ticket === ticket }
    }

    fun close(caller: WindowsPipeCaller, id: UUID) = close(caller, id, terminateOwned = false)

    private fun close(caller: WindowsPipeCaller, id: UUID, terminateOwned: Boolean) {
        val entry = synchronized(this) {
            val active = current ?: return
            require(active.caller == caller && active.id == id) { "Classifier runtime ownership mismatch" }
            check(!active.closing) { "Classifier runtime cleanup is already in progress" }
            active.retiring = true
            active.closing = true
            active.terminateOnClose = active.terminateOnClose || terminateOwned
            active
        }
        try {
            val worker = entry.worker
            if (worker != null && worker !== Thread.currentThread()) {
                worker.join(TimeUnit.SECONDS.toMillis(5))
                check(!worker.isAlive) { "Classifier staging has not stopped" }
            }
            entry.ticket?.close(entry.terminateOnClose)
            entry.ticket = null
            entry.pendingProcess?.close()
            entry.pendingProcess = null
            entry.runtime?.let { check(!runtimeInUse(it.executable)) { "Classifier runtime is still in use" } }
            // A running classifier holds its protected executable open on Windows. Deletion must
            // fail and remain retryable until the actual process exits; no unrelated PID is killed.
            entry.cleanup?.close()
            synchronized(this) {
                if (current === entry) current = null
            }
        } catch (failure: Throwable) {
            synchronized(this) { entry.closing = false }
            throw failure
        }
    }

    fun disconnect(caller: WindowsPipeCaller) {
        val id = synchronized(this) { current?.takeIf { it.caller == caller }?.id } ?: return
        close(caller, id, terminateOwned = true)
    }

    fun retryRetired() {
        val entry = synchronized(this) { current?.takeIf { it.retiring } } ?: return
        close(entry.caller, entry.id, terminateOwned = false)
    }

    fun shutdown() {
        val entry = synchronized(this) { current } ?: return
        close(entry.caller, entry.id, terminateOwned = true)
    }

    @Synchronized
    private fun requireOwner(caller: WindowsPipeCaller, id: UUID): Entry {
        caller.requireInteractiveLocal()
        val entry = checkNotNull(current) { "No classifier runtime is owned" }
        require(entry.caller == caller && entry.id == id) { "Classifier runtime ownership mismatch" }
        return entry
    }
}

internal fun classifierRuntimeInUse(executable: Path): Boolean {
    val expected = executable.toAbsolutePath().normalize().toString()
    return ProcessHandle.allProcesses().use { processes ->
        processes.anyMatch { process ->
            process.info().command().map { it.equals(expected, ignoreCase = true) }.orElse(false)
        }
    }
}
