package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette

@Composable
fun UrnetworkBalanceFrame(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier = modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                title, style = MaterialTheme.typography.titleSmall,
                color = OzeroPalette.Text, fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@Composable
fun UrnetworkTrafficProgressBar(
    usedBytes: Long,
    pendingBytes: Long,
    availableBytes: Long,
    totalBytes: Long,
    usedLabel: String,
    pendingLabel: String,
    availableLabel: String,
) {
    Box(Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)).background(OzeroPalette.Bg2)) {
        if (totalBytes > 0L) {
            Row(Modifier.fillMaxWidth().fillMaxHeight()) {
                if (usedBytes > 0L) {
                    Box(Modifier.weight(usedBytes.toFloat() / totalBytes).fillMaxHeight().background(OzeroPalette.Aqua))
                }
                if (pendingBytes > 0L) {
                    Box(
                        Modifier.weight(pendingBytes.toFloat() / totalBytes).fillMaxHeight()
                            .background(OzeroPalette.Amber),
                    )
                }
                if (availableBytes > 0L) {
                    Box(
                        Modifier.weight(availableBytes.toFloat() / totalBytes).fillMaxHeight()
                            .background(OzeroPalette.Bg2),
                    )
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        UrnetworkBalanceLegend(OzeroPalette.Aqua, usedLabel)
        UrnetworkBalanceLegend(OzeroPalette.Amber, pendingLabel)
        UrnetworkBalanceLegend(OzeroPalette.Bg2, availableLabel)
    }
}

@Composable
private fun UrnetworkBalanceLegend(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.width(12.dp).height(8.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Text(label, style = MaterialTheme.typography.labelSmall, color = OzeroPalette.Text2)
    }
}

@Composable
fun UrnetworkBalanceRow(label: String, value: String, highlight: Boolean = false) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text2)
        Text(
            value,
            style = if (highlight) MaterialTheme.typography.titleMedium else MaterialTheme.typography.bodyMedium,
            color = OzeroPalette.Text,
            fontWeight = if (highlight) FontWeight.SemiBold else FontWeight.Normal,
        )
    }
}

/** The common Android balance rows; each platform supplies its own values and formatting. */
@Suppress("LongParameterList")
@Composable
fun UrnetworkBalanceDetails(
    usedBytes: Long,
    pendingBytes: Long,
    availableBytes: Long,
    totalBytes: Long,
    usedLabel: String,
    pendingLabel: String,
    availableLabel: String,
    dailyLabel: String,
    usedValue: String,
    pendingValue: String,
    availableValue: String,
    dailyValue: String,
) {
    UrnetworkTrafficProgressBar(
        usedBytes = usedBytes,
        pendingBytes = pendingBytes,
        availableBytes = availableBytes,
        totalBytes = totalBytes,
        usedLabel = usedLabel,
        pendingLabel = pendingLabel,
        availableLabel = availableLabel,
    )
    UrnetworkBalanceRow(availableLabel, availableValue, highlight = true)
    UrnetworkBalanceRow(usedLabel, usedValue)
    if (pendingBytes > 0L) {
        UrnetworkBalanceRow(pendingLabel, pendingValue)
    }
    UrnetworkBalanceRow(dailyLabel, dailyValue)
}
