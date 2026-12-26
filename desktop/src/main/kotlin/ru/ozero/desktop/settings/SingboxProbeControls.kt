package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import ru.ozero.enginesingbox.RoutedProbeResult

@Composable
internal fun singboxProbeLabel(profileId: String, probe: SingboxProbePresentation): String {
    if (profileId in probe.pending) return desktopSingboxText("Проверка…", "Testing…")
    val result = probe.results[profileId] ?: return desktopString("singbox_latency_untested")
    result.latencyMs?.let { return desktopSingboxText("$it мс", "$it ms") }
    return desktopString(
        when {
            result.unsupported -> "singbox_latency_unsupported"
            result.reason == RoutedProbeResult.Reason.TIMEOUT -> "singbox_latency_timeout"
            result.reason in setOf(
                RoutedProbeResult.Reason.TLS,
                RoutedProbeResult.Reason.TLS_CERTIFICATE,
                RoutedProbeResult.Reason.TLS_HANDSHAKE,
            ) -> "singbox_latency_tls"
            result.reason == RoutedProbeResult.Reason.SOCKS_NOT_READY -> "singbox_latency_runtime_busy"
            else -> "singbox_latency_failed"
        }
    )
}
