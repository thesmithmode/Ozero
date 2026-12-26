package ru.ozero.desktop.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import ru.ozero.app.ui.components.TrafficCard
import ru.ozero.app.ui.components.rememberHomeTrafficState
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
    val available = traffic.hasTrafficSample || showIdleChart
    val speedAvailable = (traffic.hasTrafficSample && traffic.hasSpeedSample) ||
        (!traffic.hasTrafficSample && showIdleChart)
    val trafficState = rememberHomeTrafficState(measured.sessionStartMs)
    val sessionMs = trafficState.sessionDurationMs(measured.sessionStartMs)
    val selectedTf = trafficState.timeframe
    val history = remember(measured.samples, selectedTf) {
        bucketizeTimeAligned(measured.samples, selectedTf.seconds * 1_000L, selectedTf.buckets)
    }
    val card = modifier.fillMaxWidth().testTag(DESKTOP_TRAFFIC_CARD_TAG)
    TrafficCard(
        rxSpeed = if (speedAvailable) formatTrafficSpeed(measured.rxBps) else "—",
        txSpeed = if (speedAvailable) formatTrafficSpeed(measured.txBps) else "—",
        uptime = if (available) desktopString("stats_uptime", formatSessionDuration(sessionMs)) else "—",
        rxTotal = if (available) formatTrafficTotal(measured.rxBytes) else "—",
        txTotal = if (available) formatTrafficTotal(measured.txBytes) else "—",
        history = history,
        seconds = selectedTf.seconds,
        formatSpeed = ::formatTrafficSpeed,
        compact = compact,
        modifier = card,
        chartTag = "desktop_traffic_chart",
        chartDataAvailable = speedAvailable,
    ) { row ->
        TrafficPeriods(
            options = TrafficTimeframe.entries,
            selected = selectedTf,
            label = { desktopString(it.labelKey) },
            onSelect = { trafficState.timeframe = it },
            modifier = row.testTag("desktop_traffic_periods"),
            scroll = { it.horizontalChipScroll(rememberScrollState()) },
        )
    }
}
