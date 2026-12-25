package ru.ozero.desktop.engines.byedpi

import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopEngineOutputLogger
import ru.ozero.desktop.settings.parentBoundCommand
import ru.ozero.desktop.settings.startParentBoundProcess

internal fun interface ByeDpiProcessOwner {
    fun terminate(timeoutMillis: Long): Boolean
}

internal interface ByeDpiManagedProcess : ByeDpiProcessOwner {
    val pid: Long
    val linuxHelperLeaseId: String? get() = null
    val exitSignal: CompletableFuture<Int>
    fun observeExit(action: (Int?, Throwable?) -> Unit) {
        exitSignal.whenComplete { code, failure -> action(code, failure) }
    }
    fun isAlive(): Boolean
    fun drainOutputWithoutLogging()

    /** True only for a recognized startup bind failure, never raw process output. */
    fun reportedLocalBindCollision(): Boolean = false
    override fun terminate(timeoutMillis: Long): Boolean
}

internal fun interface ByeDpiProcessLauncher {
    fun start(executable: Path, port: Int, arguments: List<String>): ByeDpiManagedProcess
}

internal class ByeDpiLaunchException(
    message: String,
    cause: Throwable,
    val pendingProcess: ByeDpiProcessOwner,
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

internal class JvmManagedByeDpiProcess(private val process: Process) : ByeDpiManagedProcess {
    override val pid: Long = process.pid()
    override val exitSignal: CompletableFuture<Int> = process.onExit().thenApply { it.exitValue() }

    override fun isAlive(): Boolean = process.isAlive

    @Volatile private var localBindCollision = false
    private var outputReader: Thread? = null

    override fun drainOutputWithoutLogging() {
        outputReader = DesktopEngineOutputLogger("ByeDPI").drainProtocol(process.inputStream, onFinished = {}) { line ->
            if (isByeDpiLocalBindCollision(line, System.getProperty("os.name").startsWith("Windows", true))) {
                localBindCollision = true
            }
        }
    }

    override fun reportedLocalBindCollision(): Boolean {
        try {
            outputReader?.join(OUTPUT_DRAIN_TIMEOUT_MILLIS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return localBindCollision
    }

    override fun terminate(timeoutMillis: Long): Boolean {
        if (!process.isAlive) return true
        process.destroy()
        try {
            if (process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)) return true
            process.destroyForcibly()
            return process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            process.destroyForcibly()
            return !process.isAlive
        }
    }

    private companion object {
        const val OUTPUT_DRAIN_TIMEOUT_MILLIS = 200L
    }
}

/**
 * The pinned upstream listen_socket calls uniperror("bind"): error.h prints GetLastError on Windows
 * and perror on Unix. On Windows, binding with SO_REUSEADDR against a socket held with
 * SO_EXCLUSIVEADDRUSE reports WSAEACCES (10013), not WSAEADDRINUSE (10048).
 * The diagnostic omits the port; the caller also checks that its port is occupied.
 * https://github.com/hufrea/byedpi/blob/7efde1b1296eaaa187b70e951894dde17527489c/proxy.c#L965
 */
internal fun isByeDpiLocalBindCollision(line: String, windows: Boolean = false): Boolean =
    line.equals("bind: 10048", ignoreCase = true) ||
        (windows && line.equals("bind: 10013", ignoreCase = true)) ||
        line.equals("bind: Address already in use", ignoreCase = true)
