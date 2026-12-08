package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess

internal interface ByeDpiManagedProcess {
    val pid: Long
    val exitSignal: CompletableFuture<Int>
    fun isAlive(): Boolean
    fun drainOutputWithoutLogging()
    fun terminate(timeoutMillis: Long): Boolean
}

internal fun interface ByeDpiProcessLauncher {
    fun start(executable: Path, port: Int, arguments: List<String>): ByeDpiManagedProcess
}

internal class ByeDpiLaunchException(
    message: String,
    cause: Throwable,
    val pendingProcess: ByeDpiManagedProcess,
) : IOException(message, cause)

internal class JvmByeDpiProcessLauncher : ByeDpiProcessLauncher {
    override fun start(executable: Path, port: Int, arguments: List<String>): ByeDpiManagedProcess {
        val command = buildList {
            add(executable.toString())
            addAll(listOf("--ip", LOOPBACK_HOST, "--port", port.toString()))
            add("-N")
            addAll(arguments)
        }
        val process = ProcessBuilder(parentBoundCommand(command))
            .directory(executable.parent?.toFile())
            .redirectErrorStream(true)
            .let(::startParentBoundProcess)
        return JvmManagedByeDpiProcess(process)
    }

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
    }
}

private class JvmManagedByeDpiProcess(private val process: Process) : ByeDpiManagedProcess {
    override val pid: Long = process.pid()
    override val exitSignal: CompletableFuture<Int> = process.onExit().thenApply { it.exitValue() }

    override fun isAlive(): Boolean = process.isAlive

    override fun drainOutputWithoutLogging() {
        DesktopEngineOutputLogger("ByeDPI").drain(process.inputStream)
    }

    override fun terminate(timeoutMillis: Long): Boolean {
        if (!process.isAlive) return true
        process.destroy()
        if (waitFor(timeoutMillis)) return true
        process.destroyForcibly()
        return waitFor(timeoutMillis)
    }

    private fun waitFor(timeoutMillis: Long): Boolean = try {
        process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (interrupted: InterruptedException) {
        process.destroyForcibly()
        Thread.currentThread().interrupt()
        !process.isAlive
    }
}
