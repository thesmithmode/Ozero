package ru.ozero.desktop

import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.engines.warp.DesktopWarpPlatform
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeState
import ru.ozero.desktop.engines.warp.DesktopWarpRuntimeSupport
import ru.ozero.desktop.engines.warp.DesktopWarpSupport

/** Bounds UI waiting without closing or interrupting a possibly active service lease. */
internal class WindowsWarpProbeWorker(private val timeoutMillis: Long = 15_000) {
    private val active = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-windows-warp-probe").apply { isDaemon = true }
    }

    fun inspect(probe: () -> DesktopWarpRuntimeSupport): DesktopWarpRuntimeSupport {
        if (!active.compareAndSet(false, true)) return unavailable(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_BUSY)
        val waiterCancelled = AtomicBoolean(false)
        val future = try {
            executor.submit<DesktopWarpRuntimeSupport> {
                try {
                    if (waiterCancelled.get()) {
                        unavailable(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT)
                    } else {
                        probe()
                    }
                } finally {
                    active.set(false)
                }
            }
        } catch (_: RuntimeException) {
            active.set(false)
            return unavailable(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_FAILED)
        }
        return try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            // Do not cancel the native operation: its pipe may own a live network lease.
            waiterCancelled.set(true)
            unavailable(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT)
        } catch (_: InterruptedException) {
            waiterCancelled.set(true)
            Thread.currentThread().interrupt()
            unavailable(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_TIMEOUT)
        } catch (_: ExecutionException) {
            unavailable(DesktopWarpSupport.WINDOWS_SERVICE_CHECK_FAILED)
        }
    }

    private fun unavailable(reason: String) = DesktopWarpRuntimeSupport(
        state = DesktopWarpRuntimeState.PROFILE_IMPORT_ONLY,
        platform = DesktopWarpPlatform.WINDOWS_X64,
        missingRequirements = listOf(DesktopWarpSupport.WINDOWS_SERVICE_UNAVAILABLE, reason),
        connectionUnavailableReason = reason,
    )
}

internal val windowsWarpProbeWorker = WindowsWarpProbeWorker()
