package ru.ozero.app.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ozero.app.ui.MainScreenTestTags
import ru.ozero.app.ui.theme.OzeroPalette

internal val LocalChartLabelWidth = staticCompositionLocalOf<((TextLayoutResult) -> Int)?> { null }

@Composable
internal fun TrafficCard(
    rxSpeed: String,
    txSpeed: String,
    uptime: String,
    rxTotal: String,
    txTotal: String,
    history: List<Pair<Float, Float>>,
    seconds: Int,
    formatSpeed: (Double) -> String,
    compact: Boolean,
    modifier: Modifier = Modifier,
    chartTag: String = MainScreenTestTags.TRAFFIC_CHART,
    unavailableText: String? = null,
    chartDataAvailable: Boolean = true,
    periods: @Composable (Modifier) -> Unit,
) {
    val chartHeight = if (LocalDensity.current.fontScale > 1f) 120.dp else 96.dp

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.GlassFill),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (unavailableText == null) {
                TrafficStatsHeader(
                    rxSpeed = rxSpeed,
                    txSpeed = txSpeed,
                    uptime = uptime,
                    compact = compact,
                )
            } else {
                Text(unavailableText, style = MaterialTheme.typography.bodySmall, color = OzeroPalette.Text3)
            }
            LiveTrafficChart(
                history = history,
                seconds = seconds,
                formatSpeed = formatSpeed,
                compact = compact,
                dataAvailable = unavailableText == null && chartDataAvailable,
                showEmptyAxis = !chartDataAvailable,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(chartHeight)
                    .testTag(chartTag),
            )
            TrafficStatsFooter(
                periods = periods,
                rxTotal = rxTotal,
                txTotal = txTotal,
                compact = compact,
                showTotals = unavailableText == null,
            )
        }
    }
}

@Composable
private fun TrafficStatsHeader(
    rxSpeed: String,
    txSpeed: String,
    uptime: String,
    compact: Boolean,
) {
    val speed = "↓ $rxSpeed  ↑ $txSpeed"
    if (compact) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = speed,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroPalette.Text,
            )
            Text(
                text = uptime,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Text3,
                modifier = Modifier.align(Alignment.End),
            )
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = speed,
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = OzeroPalette.Text,
            )
            Text(
                text = uptime,
                style = MaterialTheme.typography.bodySmall,
                color = OzeroPalette.Text3,
            )
        }
    }
}

@Composable
private fun TrafficStatsFooter(
    periods: @Composable (Modifier) -> Unit,
    rxTotal: String,
    txTotal: String,
    compact: Boolean,
    showTotals: Boolean,
) {
    if (compact) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            periods(Modifier)
            if (showTotals) TotalsRow(rxTotal = rxTotal, txTotal = txTotal)
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            periods(Modifier.weight(1f))
            if (showTotals) TotalsRow(rxTotal = rxTotal, txTotal = txTotal)
        }
    }
}

@Composable
private fun TotalsRow(rxTotal: String, txTotal: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = "↓ $rxTotal",
            style = MaterialTheme.typography.bodySmall,
            color = OzeroPalette.Aqua,
        )
        Text(
            text = "↑ $txTotal",
            style = MaterialTheme.typography.bodySmall,
            color = OzeroPalette.Amber,
        )
    }
}

@Composable
private fun LiveTrafficChart(
    history: List<Pair<Float, Float>>,
    seconds: Int,
    formatSpeed: (Double) -> String,
    compact: Boolean,
    dataAvailable: Boolean,
    showEmptyAxis: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val colorRx = OzeroPalette.Aqua
    val colorTx = OzeroPalette.Amber
    val gridColor = OzeroPalette.Text3.copy(alpha = 0.25f)
    val borderColor = OzeroPalette.Text3.copy(alpha = 0.35f)
    val density = LocalDensity.current
    val largeText = density.fontScale > 1f

    val niceMax = remember(history) {
        val raw = if (history.isEmpty()) 0f else history.maxOf { maxOf(it.first, it.second) }
        chartNiceMax(raw)
    }
    val maxLabel = formatSpeed(niceMax.toDouble())
    val midLabel = formatSpeed((niceMax / 2).toDouble())
    val axisStyle = MaterialTheme.typography.labelSmall.copy(
        color = OzeroPalette.Text3,
        fontSize = 8.sp,
        lineHeight = 9.sp,
    )

    val measurer = rememberTextMeasurer()
    val platformWidth = LocalChartLabelWidth.current
    fun labelWidth(text: String): Dp {
        val layout = measurer.measure(text, axisStyle, softWrap = false)
        return with(density) { (platformWidth?.invoke(layout) ?: layout.size.width).toDp() }
    }
    fun labelModifier(text: String): Modifier =
        if (platformWidth == null) Modifier else Modifier.widthIn(min = labelWidth(text))
    val speedLabels = listOf(maxLabel, midLabel, "0")
    val axisWidth = maxOf(44.dp * density.fontScale, speedLabels.maxOf(::labelWidth))
    Column(modifier = modifier) {
        Row(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier
                    .width(axisWidth)
                    .fillMaxHeight()
                    .testTag(MainScreenTestTags.TRAFFIC_CHART_Y_AXIS),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                if (dataAvailable || showEmptyAxis) {
                    speedLabels.forEach {
                        val label = if (dataAvailable) it else "—"
                        Text(label, modifier = labelModifier(label), style = axisStyle)
                    }
                }
            }
            Spacer(modifier = Modifier.width(4.dp))
            Canvas(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .testTag(MainScreenTestTags.TRAFFIC_CHART_PLOT),
            ) {
                drawTrafficPlot(history, niceMax, dataAvailable, density, gridColor, borderColor, colorRx, colorTx)
            }
        }
        val timeLabels = trafficTimeLabels(seconds, compact || largeText)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = axisWidth + 4.dp, top = 4.dp)
                .testTag(MainScreenTestTags.TRAFFIC_CHART_X_AXIS),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            timeLabels.forEach { label ->
                Text(label, modifier = labelModifier(label), style = axisStyle)
            }
        }
    }
}

private fun trafficTimeLabels(seconds: Int, compact: Boolean): List<String> = if (compact) {
    listOf(
        chartTimeAgo(seconds),
        chartTimeAgo(seconds / 2),
        "now",
    )
} else {
    listOf(
        chartTimeAgo(seconds),
        chartTimeAgo(seconds * 3 / 4),
        chartTimeAgo(seconds / 2),
        chartTimeAgo(seconds / 4),
        "now",
    )
}

private fun DrawScope.drawTrafficPlot(
    history: List<Pair<Float, Float>>, niceMax: Float, dataAvailable: Boolean, density: Density,
    gridColor: Color, borderColor: Color, colorRx: Color, colorTx: Color,
) {
    val w = size.width
    val h = size.height
    val linePx = with(density) { 1.dp.toPx() }
    val gridDivs = 4
    for (i in 1 until gridDivs) {
        val y = h * i / gridDivs
        drawLine(gridColor, Offset(0f, y), Offset(w, y), linePx)
    }
    val timeDivs = 4
    for (i in 1 until timeDivs) {
        val x = w * i / timeDivs
        drawLine(gridColor, Offset(x, 0f), Offset(x, h), linePx)
    }
    drawRect(borderColor, style = Stroke(width = linePx))
    if (!dataAvailable || history.size < 2 || niceMax <= 0f) return
    val step = w / (history.size - 1)
    val curvePx = with(density) { 2.dp.toPx() }
    val stroke = Stroke(width = curvePx, cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    val pathRx = Path()
    pathRx.addPolyline(history.map { it.first }, step, h, niceMax)
    drawPath(pathRx, colorRx, style = stroke)
    val pathTx = Path()
    pathTx.addPolyline(history.map { it.second }, step, h, niceMax)
    drawPath(pathTx, colorTx, style = stroke)
}

internal fun chartTimeAgo(seconds: Int): String = when {
    seconds >= 3_600 -> "-${seconds / 3_600}h"
    seconds >= 60 -> "-${seconds / 60}m"
    else -> "-${seconds}s"
}
