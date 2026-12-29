package ru.ozero.desktop.vpn.linux

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Signals cleanup after readiness and limits termination to a helper that never became ready. */
internal class LinuxHelperBrokerProcessShutdown(
    private val process: () -> Process?,
    private val shutdownTimeoutMillis: Long,
    private val recordFailure: (String, Throwable) -> Unit,
) {
    private val unreadyTerminationStarted = AtomicBoolean(false)
    private val shutdownSignalStarted = AtomicBoolean(false)

    fun terminateUnready() {
        val launched = process() ?: return
        if (!unreadyTerminationStarted.compareAndSet(false, true)) return
        runCatching { launched.destroy() }
        signal()
        val interrupted = try {
            if (launched.waitFor(STARTUP_TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS)) return
            false
        } catch (_: InterruptedException) {
            true
        }
        try {
            forceUnreadyExit(launched)
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private fun forceUnreadyExit(launched: Process) {
        val exited = try {
            launched.destroyForcibly()
            launched.waitFor(STARTUP_TERMINATION_GRACE_MILLIS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: RuntimeException) {
            false
        }
        if (!exited) {
            recordFailure(
                "Linux helper authorization process exit could not be confirmed",
                LinuxHelperBrokerException("Linux helper authorization process exit could not be confirmed"),
            )
        }
    }

    fun signal() {
        val launched = process() ?: return
        if (!shutdownSignalStarted.compareAndSet(false, true)) return
        Thread(
            {
                if (closeInput(launched)) awaitSignaled(launched)
            },
            "ozero-linux-helper-broker-failed-shutdown",
        ).apply {
            isDaemon = true
            start()
        }
    }

    private fun closeInput(launched: Process): Boolean {
        return try {
            // EOF lets the privileged helper clean up without killing its authorization agent.
            // A blocked writer may hold the stream lock, so this runs on the signal thread.
            launched.outputStream.close()
            true
        } catch (failure: Throwable) {
            shutdownSignalStarted.set(false)
            recordFailure("Linux helper could not be signaled", failure)
            false
        }
    }

    private fun awaitSignaled(launched: Process) {
        try {
            if (!launched.waitFor(shutdownTimeoutMillis, TimeUnit.MILLISECONDS)) {
                recordFailure(
                    "Linux helper cleanup did not finish after closing broker input",
                    LinuxHelperBrokerException("Linux helper cleanup is still running"),
                )
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            recordFailure(
                "Linux helper cleanup was interrupted after closing broker input",
                LinuxHelperBrokerException("Linux helper cleanup was interrupted", interrupted),
            )
        } catch (failure: Throwable) {
            recordFailure("Linux helper cleanup could not be observed", failure)
        }
    }

    private companion object {
        const val STARTUP_TERMINATION_GRACE_MILLIS = 250L
    }
}
