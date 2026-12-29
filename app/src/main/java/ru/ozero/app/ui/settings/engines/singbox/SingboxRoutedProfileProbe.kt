package ru.ozero.app.ui.settings.engines.singbox

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.ensureActive
import ru.ozero.enginesingbox.RoutedProbeCancellation
import ru.ozero.enginesingbox.RoutedProbeResult
import ru.ozero.enginesingbox.SingboxHttp204RoutedProbe
import ru.ozero.enginesingbox.logAndroidRoutedProbe

internal suspend fun probeRouted(
    port: Int,
    timeoutMs: Int,
    deadlineNanos: Long,
    processDied: AtomicBoolean,
    probeCancellation: RoutedProbeCancellation,
): SingboxProbeOutcome {
    val probe = SingboxHttp204RoutedProbe(
        timeoutMs = timeoutMs.normalizedSingboxProbeTimeoutMs(),
        diagnostic = ::logAndroidRoutedProbe,
    )
    kotlinx.coroutines.currentCoroutineContext().ensureActive()
    if (processDied.get()) {
        return SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
    }
    if (remainingTimeoutMs(deadlineNanos) == null) {
        return SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_TIMEOUT)
    }
    return when (val result = probe.probeUntil(port, deadlineNanos, probeCancellation)) {
        is RoutedProbeResult.Success -> {
            SingboxProbeOutcome.Success(
                result.latencyMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            )
        }
        is RoutedProbeResult.Failure -> {
            if (processDied.get()) {
                SingboxProbeOutcome.Failure(SingboxProbeService.PROBE_ERROR_PROCESS_DIED)
            } else {
                result.reason.profileProbeFailure(timedOut = remainingTimeoutMs(deadlineNanos) == null)
            }
        }
    }
}

private fun remainingTimeoutMs(deadlineNanos: Long): Long? {
    val remainingNanos = deadlineNanos - System.nanoTime()
    if (remainingNanos <= 0) return null
    return TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L)
}
