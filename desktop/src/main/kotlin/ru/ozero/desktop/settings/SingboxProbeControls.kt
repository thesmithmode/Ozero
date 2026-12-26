package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.engines.SingboxProbeTimeoutSection
import ru.ozero.app.ui.settings.engines.SingboxSortChoice
import ru.ozero.desktop.desktopSurfaceOutlinedButtonColors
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

@Composable
internal fun SingboxProbeControls(
    probe: SingboxProbePresentation,
    selection: SingboxSubscriptionSelection,
    actions: SingboxSubscriptionActions,
    enabled: Boolean,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(desktopString("singbox_sort_section"), style = MaterialTheme.typography.labelLarge)
        listOf(false to "singbox_sort_by_latency", true to "singbox_sort_by_name").forEach { (byName, label) ->
            val selected = selection.sortSubscriptionProfilesByName == byName
            SingboxSortChoice(
                label = desktopString(label),
                selected = selected,
                enabled = enabled,
                modifier = Modifier.testTag("singbox-sort-" + if (byName) "name" else "latency")
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { selection.onSubscriptionProfileSortChanged(byName) },
                    ),
            )
        }
        var timeout by remember(probe.timeoutSeconds) { mutableIntStateOf(probe.timeoutSeconds) }
        SingboxProbeTimeoutSection(
            seconds = timeout,
            label = desktopString("singbox_probe_timeout_label"),
            valueLabel = desktopString("singbox_probe_timeout_value", timeout),
            hint = desktopString("singbox_probe_timeout_hint"),
            enabled = enabled,
            onChange = { timeout = it },
            onChangeFinished = { actions.onProbeTimeout(timeout) },
        )
        OutlinedButton(
            onClick = {
                if (probe.running || probe.cleanupPending) actions.onStopProbe() else actions.onProbe(null)
            },
            enabled = enabled || probe.running || probe.cleanupPending,
            modifier = Modifier.fillMaxWidth().testTag("singbox_adv_ping_all"),
            shape = RoundedCornerShape(16.dp),
            colors = desktopSurfaceOutlinedButtonColors(),
        ) {
            Text(
                when {
                    probe.cleanupPending -> desktopSingboxText("Повторить остановку", "Retry stopping")
                    probe.running -> desktopSingboxText("Отменить тест", "Cancel test")
                    else -> desktopString("singbox_ping_all_button")
                }
            )
        }
        if (probe.running && probe.total > 0) {
            val completed = (probe.total - probe.pending.size).coerceIn(0, probe.total)
            LinearProgressIndicator(progress = {
                completed.toFloat() / probe.total
            }, modifier = Modifier.fillMaxWidth())
            Text("$completed / ${probe.total}", style = MaterialTheme.typography.bodySmall)
        }
        probe.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
