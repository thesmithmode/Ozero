package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette

internal enum class DesktopSplitTunnelOption(
    val preference: DesktopSplitTunnelMode?,
    val title: String,
    val description: String,
    val available: Boolean,
) {
    AllApps(
        DesktopSplitTunnelMode.ALL,
        "Все приложения",
        "Системный трафик направляется через VPN.",
        true,
    ),
    BypassLan(
        DesktopSplitTunnelMode.BYPASS_LAN,
        "Обход локальной сети",
        "Трафик к локальным и специальным адресам идёт напрямую; публичный трафик — через VPN.",
        true,
    ),
    Allowlist(null, "Только выбранные приложения", "Разрешённые приложения идут через VPN.", false),
    Blocklist(null, "Все, кроме выбранных приложений", "Выбранные приложения обходят VPN.", false),
}

internal object DesktopSplitTunnelSupport {
    val modes = DesktopSplitTunnelOption.entries
    val apiBlocker =
        "Per-app routing требует маркировки процессов на Linux и правил Windows Filtering Platform для каждого tunnel backend."
}

@Composable
internal fun DesktopSplitTunnelScreen(
    selectedMode: DesktopSplitTunnelMode,
    onModeChange: (DesktopSplitTunnelMode) -> Unit,
    error: String? = null,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Режимы разделения трафика",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = OzeroDesktopPalette.Text,
        )
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        DesktopSplitTunnelSupport.modes.forEach { mode ->
            SplitTunnelModeCard(
                mode = mode,
                selected = mode.preference == selectedMode,
                onSelect = { mode.preference?.let(onModeChange) },
            )
        }
        SplitTunnelInfoCard(DesktopSplitTunnelSupport.apiBlocker)
    }
}

@Composable
private fun SplitTunnelModeCard(mode: DesktopSplitTunnelOption, selected: Boolean, onSelect: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().then(if (mode.available) Modifier.clickable(onClick = onSelect) else Modifier),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(mode.title, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = OzeroDesktopPalette.Text)
            Text(
                text = when {
                    selected -> "Выбрано"
                    mode.available -> "Доступно"
                    else -> "Недоступно на ПК"
                },
                style = MaterialTheme.typography.labelMedium,
                color = if (mode.available) OzeroDesktopPalette.Aqua else OzeroDesktopPalette.Text2,
            )
            Text(mode.description, style = MaterialTheme.typography.bodyMedium, color = OzeroDesktopPalette.Text2)
        }
    }
}

@Composable
private fun SplitTunnelInfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Per-app routing", style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold), color = OzeroDesktopPalette.Text)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = OzeroDesktopPalette.Text2)
        }
    }
}
