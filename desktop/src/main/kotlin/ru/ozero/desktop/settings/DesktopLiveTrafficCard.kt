package ru.ozero.desktop.settings

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import ru.ozero.desktop.OzeroDesktopPalette

internal const val DESKTOP_TRAFFIC_CARD_TAG = "desktop_traffic_stats"

/** Desktop counterpart of the Android home TrafficStatsCard: speed, uptime, live chart, timeframes, totals. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DesktopLiveTrafficCard(
    traffic: DesktopLiveTraffic,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    showIdleChart: Boolean = false,
) {
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(traffic.sessionStartMs) {
        if (traffic.sessionStartMs <= 0L) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val sessionMs = if (traffic.sessionStartMs > 0L) nowMs - traffic.sessionStartMs else 0L
    var selectedTf by remember { mutableStateOf(DesktopChartTimeframe.M1) }
    val history = remember(traffic.samples, selectedTf) {
        bucketizeTimeAligned(traffic.samples, selectedTf.seconds * 1_000L, selectedTf.buckets)
    }
    Card(
        modifier = modifier.fillMaxWidth().testTag(DESKTOP_TRAFFIC_CARD_TAG),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (traffic.hasTrafficSample || showIdleChart) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    maxItemsInEachRow = if (compact) 1 else 2,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "↓ ${formatTrafficSpeed(traffic.rxBps)}  ↑ ${formatTrafficSpeed(traffic.txBps)}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = OzeroDesktopPalette.Text,
                    )
                    Text(
                        modifier = if (compact) Modifier.fillMaxWidth() else Modifier.align(Alignment.CenterVertically),
                        textAlign = TextAlign.End,
                        text = "Время: ${formatSessionDuration(sessionMs)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroDesktopPalette.Text3,
                    )
                }
                val chartHeight = if (LocalDensity.current.fontScale > 1f) 120.dp else 96.dp
                DesktopLiveTrafficChart(
                    history, selectedTf, compact,
                    Modifier.fillMaxWidth().height(chartHeight).testTag("desktop_traffic_chart"),
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    maxItemsInEachRow = if (compact) 1 else 2,
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    // Only the totals may move below the chart controls.
                    Row(
                        modifier =
                        Modifier
                            .testTag("desktop_traffic_periods")
                            .horizontalChipScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        DesktopChartTimeframe.entries.forEach { timeframe ->
                            FilterChip(
                                selected = selectedTf == timeframe,
                                onClick = { selectedTf = timeframe },
                                label = { Text(timeframe.label, style = MaterialTheme.typography.labelSmall) },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.align(Alignment.CenterVertically),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = "↓ ${formatTrafficTotal(traffic.rxBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroDesktopPalette.Aqua,
                        )
                        Text(
                            text = "↑ ${formatTrafficTotal(traffic.txBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroDesktopPalette.Amber,
                        )
                    }
                }
            } else {
                Text(
                    text = "Счётчики трафика недоступны",
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroDesktopPalette.Text2,
                )
            }
        }
    }
}

@Composable
private fun DesktopLiveTrafficChart(
    history: List<Pair<Float, Float>>,
    selectedTf: DesktopChartTimeframe,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val colorRx = OzeroDesktopPalette.Aqua
    val colorTx = OzeroDesktopPalette.Amber
    val gridColor = OzeroDesktopPalette.Text3.copy(alpha = 0.25f)
    val borderColor = OzeroDesktopPalette.Text3.copy(alpha = 0.35f)
    val density = LocalDensity.current
    val niceMax = remember(history) {
        chartNiceMax(if (history.isEmpty()) 0f else history.maxOf { maxOf(it.first, it.second) })
    }
    val axisStyle = MaterialTheme.typography.labelSmall.copy(
        color = OzeroDesktopPalette.Text2,
        fontSize = 9.sp,
        lineHeight = 11.sp,
    )
    val speedLabels = listOf(formatTrafficSpeed(niceMax.toDouble()), formatTrafficSpeed(niceMax / 2.0), "0")
    val measurer = rememberTextMeasurer()
    val widest = speedLabels.maxOf { measurer.measure(it, axisStyle, softWrap = false).size.width }
    val axisWidth = maxOf(44.dp * density.fontScale, with(density) { widest.toDp() })
    Column(modifier = modifier) {
        Row(modifier = Modifier.weight(1f)) {
            Column(
                modifier = Modifier.width(axisWidth).fillMaxHeight(),
                verticalArrangement = Arrangement.SpaceBetween,
                horizontalAlignment = Alignment.End,
            ) {
                speedLabels.forEach { Text(it, style = axisStyle) }
            }
            Spacer(modifier = Modifier.width(4.dp))
            Canvas(modifier = Modifier.weight(1f).fillMaxHeight()) {
                val w = size.width
                val h = size.height
                val linePx = with(density) { 1.dp.toPx() }
                for (i in 1 until 4) {
                    drawLine(gridColor, Offset(0f, h * i / 4), Offset(w, h * i / 4), linePx)
                    drawLine(gridColor, Offset(w * i / 4, 0f), Offset(w * i / 4, h), linePx)
                }
                drawRect(borderColor, style = Stroke(width = linePx))
                if (history.size < 2 || niceMax <= 0f) return@Canvas
                val step = w / (history.size - 1)
                val stroke = Stroke(
                    width = with(density) { 2.dp.toPx() },
                    cap = StrokeCap.Butt,
                    join = StrokeJoin.Round,
                )
                fun polyline(values: List<Float>) = Path().apply {
                    moveTo(0f, h - values[0] / niceMax * h)
                    for (i in 1 until values.size) lineTo(i * step, h - values[i] / niceMax * h)
                }
                drawPath(polyline(history.map { it.first }), colorRx, style = stroke)
                drawPath(polyline(history.map { it.second }), colorTx, style = stroke)
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = axisWidth + 4.dp, top = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            val labels = if (compact) {
                listOf(chartTimeAgo(selectedTf.seconds), chartTimeAgo(selectedTf.seconds / 2), "now")
            } else {
                listOf(
                    chartTimeAgo(selectedTf.seconds),
                    chartTimeAgo(selectedTf.seconds * 3 / 4),
                    chartTimeAgo(selectedTf.seconds / 2),
                    chartTimeAgo(selectedTf.seconds / 4),
                    "now",
                )
            }
            labels.forEach { Text(it, style = axisStyle) }
        }
    }
}
