package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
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

internal enum class DesktopSplitTunnelMode(
    val title: String,
    val description: String,
    val available: Boolean,
) {
    AllApps(
        title = "Все приложения",
        description = "Текущий режим: desktop tunnel направляет системный трафик через VPN.",
        available = true,
    ),
    BypassLan(
        title = "Обход локальной сети",
        description = "Пока недоступно: desktop route backend не настраивает исключения для локальных сетей.",
        available = false,
    ),
    Allowlist(
        title = "Только выбранные приложения",
        description = "Пока недоступно: desktop backend не умеет направлять трафик по приложениям.",
        available = false,
    ),
    Blocklist(
        title = "Все, кроме выбранных приложений",
        description = "Пока недоступно: desktop backend не умеет направлять трафик по приложениям.",
        available = false,
    ),
}

internal object DesktopSplitTunnelSupport {
    val modes: List<DesktopSplitTunnelMode> = DesktopSplitTunnelMode.entries
    val apiBlocker: String =
        "Для per-app routing нужны правила по идентификаторам процессов на Windows и Linux, " +
            "с поддержкой этих правил в каждом desktop tunnel backend."
}

@Composable
internal fun DesktopSplitTunnelScreen(modifier: Modifier = Modifier) {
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
        DesktopSplitTunnelSupport.modes.forEach { mode ->
            SplitTunnelModeCard(mode)
        }
        SplitTunnelInfoCard(DesktopSplitTunnelSupport.apiBlocker)
    }
}

@Composable
private fun SplitTunnelModeCard(mode: DesktopSplitTunnelMode) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = mode.title,
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Text,
            )
            Text(
                text = if (mode.available) "Доступно" else "Недоступно на ПК",
                style = MaterialTheme.typography.labelMedium,
                color = if (mode.available) OzeroDesktopPalette.Aqua else OzeroDesktopPalette.Text2,
            )
            Text(
                text = mode.description,
                style = MaterialTheme.typography.bodyMedium,
                color = OzeroDesktopPalette.Text2,
            )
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
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "Что требуется для поддержки",
                style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Text,
            )
            Text(message, style = MaterialTheme.typography.bodyMedium, color = OzeroDesktopPalette.Text2)
        }
    }
}
