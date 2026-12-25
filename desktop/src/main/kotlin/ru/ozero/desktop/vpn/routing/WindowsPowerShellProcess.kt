package ru.ozero.desktop.vpn.routing

import java.util.concurrent.TimeUnit

internal object WindowsPowerShellProcess {
    fun awaitCompletion(process: Process, timeout: Long, unit: TimeUnit, cancelOutput: () -> Unit) {
        try {
            if (process.waitFor(timeout, unit)) return
        } catch (interrupted: InterruptedException) {
            cancelOutput()
            try {
                terminateAndConfirm(process)
            } catch (terminationFailure: RouteConfigurationException) {
                interrupted.addSuppressed(terminationFailure)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw RouteConfigurationException("Windows route command was interrupted", interrupted)
        }

        cancelOutput()
        terminateAndConfirm(process)
        throw RouteConfigurationException("Windows route command timed out")
    }

    internal fun terminateAndConfirm(
        process: Process,
        timeout: Long = TERMINATION_TIMEOUT_SECONDS,
        unit: TimeUnit = TimeUnit.SECONDS,
    ) {
        if (!process.isAlive) return
        require(timeout > 0L) { "Termination timeout must be positive" }
        val timeoutNanos = unit.toNanos(timeout).coerceAtLeast(1L)
        val startedAt = System.nanoTime()
        var interrupted = false
        var attempts = 0
        try {
            while (process.isAlive) {
                val remainingNanos = timeoutNanos - (System.nanoTime() - startedAt)
                if (remainingNanos <= 0L || attempts >= MAX_TERMINATION_ATTEMPTS) {
                    throw terminationTimeout(process)
                }
                attempts++
                try {
                    process.destroyForcibly()
                } catch (_: InterruptedException) {
                    interrupted = true
                } catch (_: Exception) {
                    // Keep retrying within the fixed attempt and time bounds.
                }
                try {
                    val waitNanos = minOf(remainingNanos, FORCED_SHUTDOWN_RETRY_NANOS)
                    process.waitFor(waitNanos, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun terminationTimeout(process: Process): RouteConfigurationException {
        val pid = try {
            process.pid().toString()
        } catch (_: UnsupportedOperationException) {
            "unknown"
        } catch (_: SecurityException) {
            "unknown"
        }
        return RouteConfigurationException("Timed out terminating Windows route command process (pid=$pid)")
    }

    private const val TERMINATION_TIMEOUT_SECONDS = 10L
    private const val MAX_TERMINATION_ATTEMPTS = 6
    private val FORCED_SHUTDOWN_RETRY_NANOS = TimeUnit.SECONDS.toNanos(2L)
}
