package ru.ozero.app.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.MainScreenTestTags

internal data class HomeTrafficSample(val timestampMs: Long, val rxBps: Float, val txBps: Float)

internal data class HomeTrafficModel(
    val samples: List<HomeTrafficSample>,
    val sessionStartMs: Long,
    val rxBps: Double,
    val txBps: Double,
    val rxBytes: Long,
    val txBytes: Long,
    val totalsAvailable: Boolean,
    val speedAvailable: Boolean,
    val labels: Map<TrafficTimeframe, String>,
    val formatSpeed: (Double) -> String,
    val formatTotal: (Long) -> String,
    val formatUptime: (Long) -> String,
    val cardTag: String = MainScreenTestTags.TRAFFIC_STATS,
    val chartTag: String = MainScreenTestTags.TRAFFIC_CHART,
    val periodsTag: String? = null,
    val wheelScroll: Boolean = false,
    val elapsedClock: HomeSessionElapsedClock? = null,
)

private fun HomeTrafficModel.uptimeLabel(state: HomeTrafficState): String =
    if (totalsAvailable) formatUptime(state.sessionDurationMs(sessionStartMs, elapsedClock)) else "—"

@Composable
internal fun HomeTrafficCard(model: HomeTrafficModel, compact: Boolean, modifier: Modifier = Modifier) {
    val state = rememberHomeTrafficState(model.sessionStartMs, model.elapsedClock)
    val selected = state.timeframe
    val history = remember(model.samples, selected) {
        bucketizeTrafficSamples(
            model.samples, selected.seconds * 1_000L, selected.buckets,
            HomeTrafficSample::timestampMs, HomeTrafficSample::rxBps, HomeTrafficSample::txBps,
        )
    }
    TrafficCard(
        rxSpeed = if (model.speedAvailable) model.formatSpeed(model.rxBps) else "—",
        txSpeed = if (model.speedAvailable) model.formatSpeed(model.txBps) else "—",
        uptime = model.uptimeLabel(state),
        rxTotal = if (model.totalsAvailable) model.formatTotal(model.rxBytes) else "—",
        txTotal = if (model.totalsAvailable) model.formatTotal(model.txBytes) else "—",
        history = history,
        seconds = selected.seconds,
        formatSpeed = model.formatSpeed,
        compact = compact,
        modifier = modifier.testTag(model.cardTag),
        chartTag = model.chartTag,
        chartDataAvailable = model.speedAvailable,
    ) { row ->
        TrafficPeriods(
            options = TrafficTimeframe.entries,
            selected = selected,
            label = { model.labels.getValue(it) },
            onSelect = { state.timeframe = it },
            modifier = model.periodsTag?.let { row.testTag(it) } ?: row,
            scroll = { modifier ->
                val scroll = rememberScrollState()
                val wheel = if (model.wheelScroll) {
                    Modifier.pointerInput(scroll) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                if (event.type != PointerEventType.Scroll) continue
                                val delta = event.changes.firstOrNull()?.scrollDelta ?: continue
                                if (delta.x == 0f && scroll.dispatchRawDelta(delta.y * 40.dp.toPx()) != 0f) {
                                    event.changes.forEach { it.consume() }
                                }
                            }
                        }
                    }
                } else {
                    Modifier
                }
                modifier.then(wheel).horizontalScroll(scroll)
            },
        )
    }
}
