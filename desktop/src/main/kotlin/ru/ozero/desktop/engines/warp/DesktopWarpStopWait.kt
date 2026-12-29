package ru.ozero.desktop.engines.warp

import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging

private const val STOP_TIMEOUT_SECONDS = 20L

internal data class DesktopWarpStopResult(val stopped: Boolean, val completed: Boolean)

internal fun awaitDesktopWarpStop(stopTask: Future<Boolean>): DesktopWarpStopResult {
    var completed = false
    val stopped = try {
        stopTask.get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS).also { completed = true }
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    } catch (failure: Exception) {
        DesktopApplicationExceptionLogging.recordCaught("WARP", "Stop WARP connection", failure)
        false
    }
    return DesktopWarpStopResult(stopped, completed)
}

internal fun shutdownDesktopWarpExecutors(
    executor: ExecutorService,
    trafficExecutor: ScheduledExecutorService,
    waitSeconds: Long,
) {
    executor.shutdown()
    trafficExecutor.shutdownNow()
    runCatching { executor.awaitTermination(waitSeconds, TimeUnit.SECONDS) }
}
