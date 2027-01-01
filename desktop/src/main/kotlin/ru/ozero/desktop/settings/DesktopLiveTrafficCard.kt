package ru.ozero.desktop.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ru.ozero.app.ui.components.HomeSessionElapsedClock
import ru.ozero.app.ui.components.HomeTrafficCard
import ru.ozero.app.ui.components.HomeTrafficModel
import ru.ozero.app.ui.components.HomeTrafficSample
import ru.ozero.app.ui.components.TrafficTimeframe

internal const val DESKTOP_TRAFFIC_CARD_TAG = "desktop_traffic_stats"

@Composable
internal fun desktopHomeTrafficModel(
    traffic: DesktopLiveTraffic,
    showIdleChart: Boolean = false,
): HomeTrafficModel = desktopHomeTrafficModel(traffic, showIdleChart, DesktopTrafficElapsedClock::now)

@Composable
internal fun desktopHomeTrafficModel(
    traffic: DesktopLiveTraffic,
    showIdleChart: Boolean,
    elapsedNowMs: () -> Long,
): HomeTrafficModel {
    val measured = if (traffic.hasTrafficSample) traffic else DesktopLiveTraffic.EMPTY
    val available = traffic.hasTrafficSample || showIdleChart
    val speedAvailable = (traffic.hasTrafficSample && traffic.hasSpeedSample) ||
        (!traffic.hasTrafficSample && showIdleChart)
    val uptimeTemplate = desktopString("stats_uptime", "{duration}")
    return HomeTrafficModel(
        samples = measured.samples.map { HomeTrafficSample(it.tsMs, it.rxBps, it.txBps) },
        sessionStartMs = measured.sessionStartMs,
        rxBps = measured.rxBps, txBps = measured.txBps,
        rxBytes = measured.rxBytes, txBytes = measured.txBytes,
        totalsAvailable = available, speedAvailable = speedAvailable,
        labels = mapOf(
            TrafficTimeframe.M1 to desktopString(TrafficTimeframe.M1.labelKey),
            TrafficTimeframe.M5 to desktopString(TrafficTimeframe.M5.labelKey),
            TrafficTimeframe.M30 to desktopString(TrafficTimeframe.M30.labelKey),
            TrafficTimeframe.H1 to desktopString(TrafficTimeframe.H1.labelKey),
        ),
        formatSpeed = ::formatTrafficSpeed,
        formatTotal = ::formatTrafficTotal,
        formatUptime = { uptimeTemplate.replace("{duration}", formatSessionDuration(it)) },
        cardTag = DESKTOP_TRAFFIC_CARD_TAG,
        chartTag = "desktop_traffic_chart",
        periodsTag = "desktop_traffic_periods",
        wheelScroll = true,
        elapsedClock = measured.sessionElapsedStartMs?.let { HomeSessionElapsedClock(it, elapsedNowMs) },
    )
}

@Composable
internal fun DesktopLiveTrafficCard(
    traffic: DesktopLiveTraffic,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    showIdleChart: Boolean = false,
) {
    HomeTrafficCard(desktopHomeTrafficModel(traffic, showIdleChart), compact, modifier)
}
