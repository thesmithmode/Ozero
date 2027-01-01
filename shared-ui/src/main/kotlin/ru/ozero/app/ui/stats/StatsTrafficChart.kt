package ru.ozero.app.ui.stats

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.ozero.app.ui.components.addPolyline

data class StatsChartData(
    val bucketCount: Int,
    val lines: Map<String, List<Long>>,
    val maximum: Float,
    val axisSteps: Int,
    val axisLabels: List<String>,
    val bucketLabels: List<String>,
    val colors: Map<String, Color>,
    val axisColor: Color,
)

@Composable
fun StatsTrafficChart(data: StatsChartData, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val minimumAxisWidth = if (density.fontScale > 1f) 56.dp else 44.dp
    val axisStyle = MaterialTheme.typography.labelSmall.copy(
        color = data.axisColor,
        fontSize = 8.sp,
        lineHeight = 9.sp,
    )
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Layout(
            modifier = modifier.padding(8.dp),
            content = {
                Column(
                    modifier = Modifier.testTag("traffic_chart_y_axis"),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.End,
                ) {
                    data.axisLabels.forEach { label ->
                        Text(AnnotatedString(label), style = axisStyle, softWrap = false, maxLines = 1)
                    }
                }
                Canvas(Modifier.testTag("traffic_chart_plot")) {
                    drawStatsPlot(data)
                }
                if (data.bucketLabels.isNotEmpty()) {
                    Row(
                        modifier = Modifier.testTag("traffic_chart_x_axis"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        data.bucketLabels.forEach { label ->
                            Text(AnnotatedString(label), style = axisStyle, softWrap = false, maxLines = 1)
                        }
                    }
                }
            },
        ) { measurables, constraints ->
            val width = if (constraints.hasBoundedWidth) constraints.maxWidth else constraints.minWidth
            val height = if (constraints.hasBoundedHeight) constraints.maxHeight else constraints.minHeight
            val gap = 4.dp.roundToPx().coerceAtMost(width)
            val bottomLabels = measurables.getOrNull(2)
            val bottomHeight = bottomLabels?.minIntrinsicHeight(width)?.coerceAtMost(height) ?: 0
            val plotHeight = height - bottomHeight
            val maximumAxisWidth = (width - gap - 1).coerceAtLeast(0)
            val axis = measurables[0].measure(
                Constraints(
                    minWidth = minimumAxisWidth.roundToPx().coerceAtMost(maximumAxisWidth),
                    maxWidth = maximumAxisWidth,
                    minHeight = plotHeight,
                    maxHeight = plotHeight,
                ),
            )
            val plotStart = axis.width + gap
            val plotWidth = width - plotStart
            val plot = measurables[1].measure(Constraints.fixed(plotWidth, plotHeight))
            val bottom = bottomLabels?.measure(Constraints.fixed(plotWidth, bottomHeight))
            layout(width, height) {
                axis.placeRelative(0, 0)
                plot.placeRelative(plotStart, 0)
                bottom?.placeRelative(plotStart, plotHeight)
            }
        }
    }
}

private fun DrawScope.drawStatsPlot(data: StatsChartData) {
    val w = size.width
    val h = size.height
    val linePx = 1.dp.toPx()
    for (i in 1 until data.axisSteps) {
        val y = h * i / data.axisSteps.toFloat()
        drawLine(data.axisColor.copy(alpha = 0.2f), Offset(0f, y), Offset(w, y), linePx)
    }
    drawRect(data.axisColor.copy(alpha = 0.3f), style = Stroke(width = linePx))
    if (data.bucketCount < 2 || data.maximum <= 0f) return
    val step = w / (data.bucketCount - 1)
    val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Butt, join = StrokeJoin.Miter)
    val xScale = if (layoutDirection == LayoutDirection.Rtl) -1f else 1f
    scale(scaleX = xScale, scaleY = 1f) {
        data.lines.forEach { (engineId, values) ->
            val path = Path()
            path.addPolyline(values.map { it.toFloat() }, step, h, data.maximum)
            drawPath(path, data.colors.getValue(engineId), style = stroke)
        }
    }
}
