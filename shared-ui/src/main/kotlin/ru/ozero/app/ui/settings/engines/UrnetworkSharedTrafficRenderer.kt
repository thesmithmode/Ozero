package ru.ozero.app.ui.settings.engines

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.theme.OzeroPalette
import java.time.format.DateTimeFormatter
import java.time.LocalDate
import java.util.Locale

data class SharedTrafficDay(val date: LocalDate, val bytes: Long)
data class SharedTrafficState(val unpaidBytes: Long, val isLoading: Boolean, val dailyBytes: List<SharedTrafficDay>)
data class SharedTrafficLabels(
    val title: String, val back: String, val chartTitle: String, val chartEmpty: String, val provided: String,
    val formatBytes: (Long) -> String, val peak: (String) -> String,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UrnetworkSharedTrafficRenderer(
    state: SharedTrafficState,
    labels: SharedTrafficLabels,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(labels.title) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = labels.back)
                    }
                },
            )
        },
    ) { padding ->
        if (state.isLoading && state.dailyBytes.all { it.bytes == 0L } && state.unpaidBytes == 0L) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .testTag(SharedTrafficTags.LOADING),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.testTag(SharedTrafficTags.LOADING_INDICATOR),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp)
                    .verticalScroll(rememberScrollState())
                    .testTag(SharedTrafficTags.CONTENT),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                SharedTrafficChartCard(dailyBytes = state.dailyBytes, labels = labels)
                SharedTrafficTotalCard(totalBytes = state.unpaidBytes, labels = labels)
            }
        }
    }
}

object SharedTrafficTags {
    const val LOADING = "urnetwork_shared_traffic_loading"
    const val LOADING_INDICATOR = "urnetwork_shared_traffic_loading_indicator"
    const val CONTENT = "urnetwork_shared_traffic_content"
}

@Composable
private fun SharedTrafficChartCard(dailyBytes: List<SharedTrafficDay>, labels: SharedTrafficLabels) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("urnetwork_shared_traffic_chart"),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = labels.chartTitle,
                style = MaterialTheme.typography.titleSmall,
                color = OzeroPalette.Text,
                fontWeight = FontWeight.SemiBold,
            )
            val maxBytes = dailyBytes.maxOfOrNull { it.bytes } ?: 0L
            if (maxBytes == 0L) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = labels.chartEmpty,
                        style = MaterialTheme.typography.bodySmall,
                        color = OzeroPalette.Text2,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                BarChart(dailyBytes = dailyBytes, maxBytes = maxBytes)
                ChartXAxisLabels(dailyBytes = dailyBytes)
                Text(
                    text = labels.peak(labels.formatBytes(maxBytes)),
                    style = MaterialTheme.typography.bodySmall,
                    color = OzeroPalette.Text2,
                )
            }
        }
    }
}

@Composable
private fun BarChart(dailyBytes: List<SharedTrafficDay>, maxBytes: Long) {
    val bars = dailyBytes.size.coerceAtLeast(1)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(140.dp),
    ) {
        drawChart(dailyBytes = dailyBytes, maxBytes = maxBytes, bars = bars)
    }
}

private fun DrawScope.drawChart(dailyBytes: List<SharedTrafficDay>, maxBytes: Long, bars: Int) {
    val barColor = OzeroPalette.Aqua
    val gapPx = 4f
    val totalGap = gapPx * (bars - 1).coerceAtLeast(0)
    val barWidth = ((size.width - totalGap) / bars).coerceAtLeast(1f)
    dailyBytes.forEachIndexed { index, entry ->
        val ratio = if (maxBytes <= 0L) 0f else entry.bytes.toFloat() / maxBytes
        val barHeight = (size.height * ratio).coerceAtLeast(1f)
        val x = index * (barWidth + gapPx)
        val y = size.height - barHeight
        drawRect(
            color = barColor,
            topLeft = Offset(x = x, y = y),
            size = Size(width = barWidth, height = barHeight),
        )
    }
}

@Composable
private fun ChartXAxisLabels(dailyBytes: List<SharedTrafficDay>) {
    val fmt = DateTimeFormatter.ofPattern("d MMM", Locale.getDefault())
    val first = dailyBytes.firstOrNull()?.date
    val last = dailyBytes.lastOrNull()?.date
    if (first == null || last == null) return
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = first.format(fmt),
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Text2,
        )
        Text(
            text = last.format(fmt),
            style = MaterialTheme.typography.labelSmall,
            color = OzeroPalette.Text2,
        )
    }
}

@Composable
private fun SharedTrafficTotalCard(totalBytes: Long, labels: SharedTrafficLabels) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("urnetwork_shared_traffic_total"),
        colors = CardDefaults.cardColors(containerColor = OzeroPalette.Bg1),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth().padding(16.dp)) {
            val compact = maxWidth < 360.dp || LocalDensity.current.fontScale > 1f
            if (compact) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SharedTrafficTotal(labelPadding = Modifier, totalBytes = totalBytes, labels = labels)
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SharedTrafficTotal(
                        labelPadding = Modifier.padding(end = 8.dp), totalBytes = totalBytes, labels = labels,
                    )
                }
            }
        }
    }
}

@Composable
private fun SharedTrafficTotal(labelPadding: Modifier, totalBytes: Long, labels: SharedTrafficLabels) {
    Text(
        text = labels.provided,
        style = MaterialTheme.typography.bodyMedium,
        color = OzeroPalette.Text2,
        modifier = labelPadding,
    )
    Text(
        text = labels.formatBytes(totalBytes),
        style = MaterialTheme.typography.titleMedium,
        color = OzeroPalette.Text,
        fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.End,
    )
}
