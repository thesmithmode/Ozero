package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.weight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.engines.warp.DesktopWarpConnection

@Composable
internal fun DesktopTrafficStatsScreen(
    modifier: Modifier = Modifier,
    warpSnapshot: DesktopWarpConnection.Snapshot,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Трафик WARP",
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold),
            color = OzeroDesktopPalette.Text,
        )
        if (warpSnapshot.receivedBytes == null || warpSnapshot.sentBytes == null) {
            TrafficInfoCard("Счётчики появятся после подключения Linux WARP.")
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                TrafficCounterCard("Получено", warpSnapshot.receivedBytes, Modifier.weight(1f))
                TrafficCounterCard("Отправлено", warpSnapshot.sentBytes, Modifier.weight(1f))
            }
            TrafficInfoCard("Данные интерфейса WARP за текущий сеанс. Значения обновляются раз в секунду.")
        }
    }
}

@Composable
private fun TrafficCounterCard(label: String, bytes: Long, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
            Text(
                formatTrafficBytes(bytes),
                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroDesktopPalette.Aqua,
            )
        }
    }
}

@Composable
private fun TrafficInfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            text = message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

private fun formatTrafficBytes(value: Long): String {
    if (value < 1024) return "$value B"
    val units = listOf("KiB", "MiB", "GiB", "TiB")
    var amount = value.toDouble()
    var unit = units.first()
    for (candidate in units) {
        unit = candidate
        amount /= 1024.0
        if (amount < 1024.0 || candidate == units.last()) break
    }
    return "%.1f %s".format(java.util.Locale.ROOT, amount, unit)
}
