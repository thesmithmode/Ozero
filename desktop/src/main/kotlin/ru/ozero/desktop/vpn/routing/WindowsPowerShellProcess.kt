package ru.ozero.desktop.vpn.routing

import java.util.concurrent.TimeUnit

internal object WindowsPowerShellProcess {
    fun awaitCompletion(process: Process, timeout: Long, unit: TimeUnit, cancelOutput: () -> Unit) {
        try {
            if (process.waitFor(timeout, unit)) return
        } catch (interrupted: InterruptedException) {
            cancelOutput()
            terminateAndConfirm(process)
            Thread.currentThread().interrupt()
            throw RouteConfigurationException("Windows route command was interrupted", interrupted)
        }

        cancelOutput()
        terminateAndConfirm(process)
        throw RouteConfigurationException("Windows route command timed out")
    }

    private fun terminateAndConfirm(process: Process) {
        if (!process.isAlive) return
        var interrupted = false
        try {
            while (process.isAlive) {
                try {
                    process.destroyForcibly()
                } catch (failure: Throwable) {
                    if (failure is InterruptedException) interrupted = true
                }
                try {
                    process.waitFor(FORCED_SHUTDOWN_RETRY_SECONDS, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private const val FORCED_SHUTDOWN_RETRY_SECONDS = 2L
}
