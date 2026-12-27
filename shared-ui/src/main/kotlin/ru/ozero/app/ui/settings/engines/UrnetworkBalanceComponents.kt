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

data class UrnetworkBalanceDetailsState(
    val usedBytes: Long,
    val pendingBytes: Long,
    val availableBytes: Long,
    val totalBytes: Long,
    val usedLabel: String,
    val pendingLabel: String,
    val availableLabel: String,
    val dailyLabel: String,
    val usedValue: String,
    val pendingValue: String,
    val availableValue: String,
    val dailyValue: String,
)

enum class UrnetworkBalanceMessageStyle { SECONDARY, NORMAL, ERROR }

data class UrnetworkBalanceCardState(
    val title: String,
    val details: UrnetworkBalanceDetailsState? = null,
    val message: String? = null,
    val messageStyle: UrnetworkBalanceMessageStyle = UrnetworkBalanceMessageStyle.SECONDARY,
    val stats: List<Pair<String, String>> = emptyList(),
)

@Composable
fun UrnetworkBalanceCard(state: UrnetworkBalanceCardState, modifier: Modifier = Modifier) {
    UrnetworkBalanceFrame(title = state.title, modifier = modifier) {
        state.details?.let { detail ->
            UrnetworkBalanceDetails(
                detail.usedBytes, detail.pendingBytes, detail.availableBytes, detail.totalBytes,
                detail.usedLabel, detail.pendingLabel, detail.availableLabel, detail.dailyLabel,
                detail.usedValue, detail.pendingValue, detail.availableValue, detail.dailyValue,
            )
        }
        if (state.stats.isNotEmpty()) {
            androidx.compose.material3.HorizontalDivider(color = OzeroPalette.Line)
            state.stats.forEach { (label, value) ->
                Row(
                    Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(label, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text2)
                    Text(value, style = MaterialTheme.typography.bodyMedium, color = OzeroPalette.Text2)
                }
            }
        }
        state.message?.let { message ->
            when (state.messageStyle) {
                UrnetworkBalanceMessageStyle.SECONDARY -> Text(
                    message, style = MaterialTheme.typography.bodySmall, color = OzeroPalette.Text2,
                )
                UrnetworkBalanceMessageStyle.NORMAL -> Text(message)
                UrnetworkBalanceMessageStyle.ERROR -> Text(message, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}
