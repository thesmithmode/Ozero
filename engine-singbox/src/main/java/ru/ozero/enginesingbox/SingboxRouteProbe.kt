package ru.ozero.enginesingbox

import kotlinx.coroutines.CancellationException
import ru.ozero.enginescore.PersistentLoggers
import ru.ozero.enginescore.ProbeResult

internal suspend fun probeSingboxRoute(
    port: Int,
    session: ManualProfileSession?,
    routedProbe: () -> SingboxRoutedProbe,
    isCurrent: () -> Boolean,
    chainMode: () -> Boolean,
): ProbeResult {
    if (!isCurrent()) return ProbeResult.Failure("stale sing-box probe")
    val result = if (session == null) {
        routedProbe().probe(port)
    } else {
        try {
            session.probe(port, routedProbe())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            RoutedProbeResult.Failure(RoutedProbeResult.Reason.IO)
        }
    }
    if (!isCurrent()) return ProbeResult.Failure("stale sing-box probe")
    return when (result) {
        is RoutedProbeResult.Success -> ProbeResult.Success(latencyMs = result.latencyMs)
        is RoutedProbeResult.Failure -> {
            PersistentLoggers.warn(
                "SingboxEngine",
                "probe failed: reason=${result.reason} port=$port " +
                    "chainMode=${chainMode()} runtimeRunning=true",
            )
            ProbeResult.Failure(
                result.reason.probeFailureMessage(),
                code = ProbeResult.Failure.Code.ROUTED_PROBE_FAILED,
            )
        }
    }
}
