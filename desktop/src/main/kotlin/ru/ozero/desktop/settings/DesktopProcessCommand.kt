package ru.ozero.desktop.settings

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Makes Linux child processes terminate when the desktop JVM exits unexpectedly. */
internal fun parentBoundCommand(command: List<String>): List<String> = parentBoundCommand(command, false)

internal fun parentBoundCommand(command: List<String>, noNewPrivileges: Boolean): List<String> {
    require(command.isNotEmpty()) { "Process command must not be empty" }
    if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return command
    val options = listOf(SETPRIV, "--pdeathsig=TERM") + if (noNewPrivileges) listOf("--no-new-privs") else emptyList()
    return options + "--" + command
}

private const val SETPRIV = "/usr/bin/setpriv"

internal fun startParentBoundProcess(builder: ProcessBuilder): Process {
    CancelledLaunchOwnership.retry()
    if (!isLinuxParentBoundCommand(builder.command())) return builder.start()
    return LinuxParentBoundProcessLauncher.start(builder)
}

/** A native child (such as the Polkit agent) applies PR_SET_PDEATHSIG itself.
 * Keep its creating thread alive for the JVM lifetime without modifying its command.
 */
internal fun startSelfParentBoundLinuxProcess(builder: ProcessBuilder): Process {
    CancelledLaunchOwnership.retry()
    if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return builder.start()
    return LinuxParentBoundProcessLauncher.start(builder)
}

private fun isLinuxParentBoundCommand(command: List<String>): Boolean =
    System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
        command.size >= 3 &&
        command[0] == SETPRIV &&
        command[1] == "--pdeathsig=TERM" &&
        (command[2] == "--" || (command[2] == "--no-new-privs" && command.getOrNull(3) == "--"))

private object LinuxParentBoundProcessLauncher {
    private val requests = LinkedBlockingQueue<LaunchRequest>()

    init {
        Thread(::launchLoop, "ozero-linux-process-launcher").apply {
            isDaemon = true
            start()
        }
    }

    fun start(builder: ProcessBuilder): Process {
        val request = LaunchRequest(builder)
        try {
            requests.put(request)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw interrupted
        }
        try {
            return request.await()
        } catch (interrupted: InterruptedException) {
            try {
                request.cancelOrWaitForStart()?.let { cleanupCancelledLaunch(it, interrupted) }
            } finally {
                Thread.currentThread().interrupt()
            }
            throw interrupted
        }
    }

    private fun launchLoop() {
        while (true) {
            val request = try {
                requests.take()
            } catch (_: InterruptedException) {
                continue
            }
            if (!request.begin()) continue
            try {
                request.complete(request.builder.start(), null)
            } catch (failure: Throwable) {
                request.complete(null, failure)
            }
        }
    }

    private class LaunchRequest(val builder: ProcessBuilder) {
        private val lock = Any()
        private val completed = CountDownLatch(1)
        private var process: Process? = null
        private var failure: Throwable? = null
        private var started = false
        private var cancelled = false

        fun begin(): Boolean = synchronized(lock) {
            if (cancelled) {
                completed.countDown()
                false
            } else {
                started = true
                true
            }
        }

        fun complete(child: Process?, error: Throwable?) {
            process = child
            failure = error
            completed.countDown()
        }

        @Throws(InterruptedException::class)
        fun await(): Process {
            completed.await()
            failure?.let { throw it }
            return checkNotNull(process)
        }

        fun cancelOrWaitForStart(): Process? {
            synchronized(lock) {
                if (!started) {
                    cancelled = true
                    completed.countDown()
                    return null
                }
            }
            var interrupted = false
            while (true) {
                try {
                    completed.await()
                    break
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            return process
        }
    }
}

internal fun cleanupCancelledLaunch(
    process: Process,
    interrupted: InterruptedException,
    nanoTime: () -> Long = System::nanoTime,
) {
    try {
        stopCancelledLaunch(process, nanoTime)
    } catch (cleanupFailure: RuntimeException) {
        interrupted.addSuppressed(cleanupFailure)
    }
}

internal fun stopCancelledLaunch(process: Process, nanoTime: () -> Long = System::nanoTime) {
    if (!process.isAlive) return
    var interrupted = Thread.interrupted()
    try {
        var destroyFailure: RuntimeException? = null
        try {
            process.destroy()
        } catch (failure: RuntimeException) {
            destroyFailure = failure
        }
        if (!interrupted && destroyFailure == null) {
            val stopped = try {
                process.waitFor(STOP_GRACE_MILLIS, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
                false
            }
            if (stopped) return
        }
        forceCancelledLaunchStop(process, destroyFailure, nanoTime)
        if (process.isAlive) {
            val failure = CancelledLaunchStillRunningException(process)
            destroyFailure?.let(failure::addSuppressed)
            throw failure
        }
        destroyFailure?.let { throw it }
    } catch (failure: RuntimeException) {
        if (process.isAlive) CancelledLaunchOwnership.retain(process)
        throw failure
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

private fun forceCancelledLaunchStop(process: Process, destroyFailure: RuntimeException?, nanoTime: () -> Long) {
    try {
        process.destroyForcibly()
    } catch (failure: RuntimeException) {
        destroyFailure?.let(failure::addSuppressed)
        throw failure
    }
    val deadline = nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MILLIS)
    var interrupted = false
    try {
        while (process.isAlive) {
            val remaining = deadline - nanoTime()
            if (remaining <= 0) break
            try {
                process.waitFor(remaining, TimeUnit.NANOSECONDS)
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
    } finally {
        if (interrupted) Thread.currentThread().interrupt()
    }
}

internal class CancelledLaunchStillRunningException(val process: Process) :
    IllegalStateException("Cancelled child process did not terminate")

internal object CancelledLaunchOwnership {
    private val processes = ConcurrentHashMap.newKeySet<Process>()

    fun contains(process: Process): Boolean = process in processes

    fun retry() {
        processes.forEach { process ->
            try {
                if (process.isAlive) process.destroyForcibly()
                if (!process.isAlive) processes.remove(process)
            } catch (_: RuntimeException) {
                // Keep the child for a later retry.
            }
        }
    }

    fun retain(process: Process) {
        processes.add(process)
        try {
            process.onExit().whenComplete { _, failure ->
                if (failure == null) processes.remove(process)
            }
        } catch (_: RuntimeException) {
            // Retain ownership if exit notification cannot be registered.
        }
    }
}

private const val STOP_GRACE_MILLIS = 500L
