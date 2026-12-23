package ru.ozero.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.settings.NavRow
import ru.ozero.desktop.settings.desktopString
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.enginewarp.DnsPresets
import java.util.Locale

internal fun desktopIpv6Available(manualEngineId: String?): Boolean = manualEngineId == null ||
    manualEngineId in setOf(
        DesktopEngineOption.BYEDPI.name,
        DesktopEngineOption.FPTN.name,
        DesktopEngineOption.MASQUE.name,
        DesktopEngineOption.SINGBOX.name,
        DesktopEngineOption.URNETWORK.name,
        DesktopEngineOption.WARP.name,
    )

/** Preserve the preference, but only pass it to proxy runtimes whose UI capability allows IPv6. */
internal fun desktopIpv6EnabledForEngine(preferenceEnabled: Boolean, engineId: String): Boolean =
    preferenceEnabled && desktopIpv6Available(engineId.uppercase(Locale.ROOT))

internal fun desktopIpv6Summary(available: Boolean): String = if (available) {
    "IPv6 трафик маршрутизируется через VPN только если выбранный движок и его профиль поддерживают IPv6. " +
        "Настройка не добавляет поддержку IPv6 движку или профилю."
} else {
    "Выбранный движок не маршрутизирует IPv6 через VPN. " +
        "Переключатель сохраняет настройку только для движков с поддержкой IPv6."
}

internal data class DesktopIpv6Settings(
    val enabled: Boolean,
    val available: Boolean,
    val onToggle: (Boolean) -> Unit,
    val saveError: String? = null,
    val editable: Boolean = true,
)

internal data class DesktopDnsSettings(
    val selectedPresetId: String,
    val onPresetSelected: (String) -> Unit,
)

internal data class DesktopNetworkSettings(
    val ipv6: DesktopIpv6Settings,
    val dnsPresetId: String,
    val gfVpnSupported: Boolean = GfVpnV2Runtime.bundled().supported,
)

@Composable
internal fun DesktopDnsSettingsEntry(selectedPresetId: String, onOpen: () -> Unit) {
    val selected = DnsPresets.ALL.first { it.id == selectedPresetId }
    NavRow(
        desktopString("desktop_dns_tun"),
        "${selected.name} · ${selected.servers.first { '.' in it }}",
        onClick = onOpen,
    )
}

@Composable
internal fun DesktopDnsSettingsScreen(
    modifier: Modifier = Modifier,
    settings: DesktopDnsSettings,
    preferencesError: String? = null,
) {
    var dialogOpen by remember { mutableStateOf(false) }
    Column(
        modifier = modifier.fillMaxWidth().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            "Выбранный DNS используется для трафика через VPN в policy-TUN. Для правил DIRECT используется " +
                "отдельный DNS Яндекса.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        preferencesError?.let { error ->
            Text(error, color = MaterialTheme.colorScheme.error)
        }
        NavRow(
            "DNS-сервер",
            DnsPresets.ALL.first { it.id == settings.selectedPresetId }.let { preset ->
                "${preset.name} · ${preset.servers.first { '.' in it }}"
            },
            onClick = { dialogOpen = true },
        )
        if (dialogOpen) {
            AlertDialog(
                onDismissRequest = { dialogOpen = false },
                title = { Text("DNS-сервер") },
                text = {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 360.dp)
                            .verticalScroll(rememberScrollState())
                            .selectableGroup(),
                    ) {
                        Text(
                            "Для policy-TUN используется основной IPv4-адрес выбранного пресета.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        DnsPresets.ALL.forEach { preset ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .selectable(
                                        selected = preset.id == settings.selectedPresetId,
                                        role = Role.RadioButton,
                                    ) {
                                        settings.onPresetSelected(preset.id)
                                        dialogOpen = false
                                    }
                                    .padding(vertical = 6.dp)
                                    .testTag("desktop-dns-preset-${preset.id}"),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = preset.id == settings.selectedPresetId,
                                    onClick = null,
                                )
                                Column(modifier = Modifier.padding(start = 8.dp)) {
                                    Text(preset.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        preset.servers.first { '.' in it },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
}
