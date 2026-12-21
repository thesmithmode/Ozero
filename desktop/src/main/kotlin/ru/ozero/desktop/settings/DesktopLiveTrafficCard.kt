package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import ru.ozero.app.ui.components.TrafficCard
import ru.ozero.app.ui.components.TrafficPeriods
import ru.ozero.app.ui.components.TrafficTimeframe
import ru.ozero.desktop.OzeroDesktopPalette

internal const val DESKTOP_TRAFFIC_CARD_TAG = "desktop_traffic_stats"

/** Desktop counterpart of the Android home TrafficStatsCard: speed, uptime, live chart, timeframes, totals. */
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
    var selectedTf by remember { mutableStateOf(TrafficTimeframe.M1) }
    val history = remember(traffic.samples, selectedTf) {
        bucketizeTimeAligned(traffic.samples, selectedTf.seconds * 1_000L, selectedTf.buckets)
    }
    val card = modifier.fillMaxWidth().testTag(DESKTOP_TRAFFIC_CARD_TAG)
    if (!traffic.hasTrafficSample && !showIdleChart) {
        Card(
            modifier = card,
            colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.GlassFill),
            shape = RoundedCornerShape(20.dp),
        ) {
            Text(
                text = desktopString("desktop_traffic_unavailable"),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                style = MaterialTheme.typography.bodySmall,
                color = OzeroDesktopPalette.Text2,
            )
        }
        return
    }
    TrafficCard(
        rxSpeed = formatTrafficSpeed(traffic.rxBps),
        txSpeed = formatTrafficSpeed(traffic.txBps),
        uptime = desktopString("stats_uptime", formatSessionDuration(sessionMs)),
        rxTotal = formatTrafficTotal(traffic.rxBytes),
        txTotal = formatTrafficTotal(traffic.txBytes),
        history = history,
        seconds = selectedTf.seconds,
        formatSpeed = ::formatTrafficSpeed,
        compact = compact,
        modifier = card,
        chartTag = "desktop_traffic_chart",
    ) { row ->
        TrafficPeriods(
            options = TrafficTimeframe.entries,
            selected = selectedTf,
            label = { desktopString(it.labelKey) },
            onSelect = { selectedTf = it },
            modifier = row.testTag("desktop_traffic_periods"),
            scroll = { it.horizontalChipScroll(rememberScrollState()) },
        )
    }
}
