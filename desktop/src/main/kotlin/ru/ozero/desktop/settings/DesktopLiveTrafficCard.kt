package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.delay
import ru.ozero.app.ui.components.TrafficCard
import ru.ozero.app.ui.components.TrafficPeriods
import ru.ozero.app.ui.components.TrafficTimeframe

internal const val DESKTOP_TRAFFIC_CARD_TAG = "desktop_traffic_stats"

/** Desktop counterpart of the Android home TrafficStatsCard: speed, uptime, live chart, timeframes, totals. */
@Composable
internal fun DesktopLiveTrafficCard(
    traffic: DesktopLiveTraffic,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    showIdleChart: Boolean = false,
) {
    val measured = if (traffic.hasTrafficSample) traffic else DesktopLiveTraffic.EMPTY
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(measured.sessionStartMs) {
        if (measured.sessionStartMs <= 0L) return@LaunchedEffect
        while (true) {
            nowMs = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val sessionMs = if (measured.sessionStartMs > 0L) nowMs - measured.sessionStartMs else 0L
    var selectedTf by remember { mutableStateOf(TrafficTimeframe.M1) }
    val history = remember(measured.samples, selectedTf) {
        bucketizeTimeAligned(measured.samples, selectedTf.seconds * 1_000L, selectedTf.buckets)
    }
    val card = modifier.fillMaxWidth().testTag(DESKTOP_TRAFFIC_CARD_TAG)
    TrafficCard(
        rxSpeed = formatTrafficSpeed(measured.rxBps),
        txSpeed = formatTrafficSpeed(measured.txBps),
        uptime = desktopString("stats_uptime", formatSessionDuration(sessionMs)),
        rxTotal = formatTrafficTotal(measured.rxBytes),
        txTotal = formatTrafficTotal(measured.txBytes),
        history = history,
        seconds = selectedTf.seconds,
        formatSpeed = ::formatTrafficSpeed,
        compact = compact,
        modifier = card,
        chartTag = "desktop_traffic_chart",
        unavailableText = if (!traffic.hasTrafficSample && !showIdleChart) {
            desktopString("desktop_traffic_unavailable")
        } else {
            null
        },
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
