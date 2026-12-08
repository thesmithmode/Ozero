package ru.ozero.desktop

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.enginewarp.DnsPresets

internal fun desktopIpv6Available(manualEngineId: String?): Boolean = manualEngineId == null ||
    manualEngineId in setOf(
        DesktopEngineOption.BYEDPI.name,
        DesktopEngineOption.FPTN.name,
        DesktopEngineOption.MASQUE.name,
        DesktopEngineOption.SINGBOX.name,
        DesktopEngineOption.URNETWORK.name,
        DesktopEngineOption.WARP.name,
    )

internal fun desktopIpv6Summary(available: Boolean): String = if (available) {
    "IPv6 трафик маршрутизируется через VPN только если выбранный движок и его профиль поддерживают IPv6. " +
        "Настройка не добавляет поддержку IPv6 движку или профилю."
} else {
    "Выбранный движок не маршрутизирует IPv6 через VPN. Настройка сохранена для движков с поддержкой IPv6."
}

internal data class DesktopIpv6Settings(
    val enabled: Boolean,
    val available: Boolean,
    val onToggle: (Boolean) -> Unit,
)

internal data class DesktopDnsSettings(
    val selectedPresetId: String,
    val onPresetSelected: (String) -> Unit,
)

internal data class DesktopNetworkSettings(
    val ipv6: DesktopIpv6Settings,
    val dns: DesktopDnsSettings,
)

@Composable
internal fun DesktopDnsSettingsRow(settings: DesktopDnsSettings) {
    var dialogOpen by remember { mutableStateOf(false) }
    val selected = DnsPresets.ALL.first { it.id == settings.selectedPresetId }
    SettingsNavRow(
        "DNS-сервер",
        "${selected.name} · ${selected.servers.first { '.' in it }}",
        onClick = { dialogOpen = true },
    )
    if (dialogOpen) {
        AlertDialog(
            onDismissRequest = { dialogOpen = false },
            title = { Text("DNS-сервер") },
            text = {
                Column(modifier = Modifier.height(360.dp).verticalScroll(rememberScrollState())) {
                    Text(
                        "Для policy-TUN используется основной IPv4-адрес выбранного пресета.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    DnsPresets.ALL.forEach { preset ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    settings.onPresetSelected(preset.id)
                                    dialogOpen = false
                                }
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = preset.id == settings.selectedPresetId, onClick = null)
                            Column(modifier = Modifier.padding(start = 8.dp)) {
                                Text(preset.name)
                                Text(
                                    preset.servers.first { '.' in it },
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { dialogOpen = false }) { Text("Закрыть") }
            },
        )
    }
}
