package ru.ozero.desktop.settings

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.ozero.app.ui.stats.StatsChartData
import ru.ozero.app.ui.stats.StatsChartLegend
import ru.ozero.app.ui.stats.StatsEngineFilterRow
import ru.ozero.app.ui.stats.StatsPeriods
import ru.ozero.app.ui.stats.StatsSummary
import ru.ozero.app.ui.stats.StatsTrafficChart
import ru.ozero.app.ui.stats.TrafficStatsList
import ru.ozero.desktop.LocalDesktopSessionStatus
import ru.ozero.desktop.OzeroDesktopPalette
import ru.ozero.desktop.desktopSurfaceTextButtonColors
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ENGINE_ORDER =
    listOf("BYEDPI", "URNETWORK", "WARP", "SINGBOX", "FPTN", "OPERA", "MASQUE", "GFVPN")

internal const val DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG = "desktop-traffic-stats-list"

@Composable
internal fun DesktopTrafficStatsScreen(
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    sessions: List<DesktopTrafficSession>,
    liveWarpSnapshot: DesktopWarpConnection.Snapshot,
    liveEngineId: String? = null,
    error: String? = null,
    onDeleteSession: (String) -> Unit = {},
    onClearSessions: () -> Unit = {},
) {
    var timeframe by remember { mutableStateOf(DesktopTrafficTimeframe.WEEK) }
    var engineFilter by remember { mutableStateOf(emptySet<String>()) }
    var sessionsExpanded by remember { mutableStateOf(false) }
    var sessionSort by remember { mutableStateOf(DesktopSessionSort.TIME_DESC) }
    val nowMs = remember(sessions, timeframe, engineFilter, sessionSort) { System.currentTimeMillis() }
    val stats = remember(sessions, timeframe, engineFilter, sessionSort, nowMs) {
        DesktopTrafficStatsModel.build(sessions, timeframe, engineFilter, sessionSort, nowMs)
    }

    // A deleted engine's last session must not leave a hidden filter masking the remaining history.
    LaunchedEffect(stats.availableEngines) {
        engineFilter = engineFilter.intersect(stats.availableEngines.toSet())
    }

    val engineColors = OzeroDesktopPalette.EngineChartColors
    val chartHeight = if (LocalDensity.current.fontScale > 1f) 216.dp else 180.dp
    TrafficStatsList(
        state = listState,
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp).testTag(DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG),
    ) {
        if (liveWarpSnapshot.state in setOf(
                DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                DesktopWarpConnection.State.VERIFIED,
            )
        ) {
            item {
                if (liveWarpSnapshot.receivedBytes != null && liveWarpSnapshot.sentBytes != null) {
                    LiveTrafficRow(liveWarpSnapshot.receivedBytes, liveWarpSnapshot.sentBytes)
                } else {
                    val status = LocalDesktopSessionStatus.current
                    val message = when {
                        status == null ->
                            desktopString("desktop_stats_warp_no_counters")
                        liveWarpSnapshot.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ->
                            desktopString("desktop_stats_warp_verifying")
                        else -> desktopString("desktop_stats_warp_status", status)
                    }
                    TrafficInfoCard(message)
                }
            }
        }
        if (
            liveEngineId != null &&
            !removedDesktopEngine(liveEngineId) &&
            !liveEngineId.equals("WARP", ignoreCase = true)
        ) {
            item {
                TrafficInfoCard(
                    desktopString("desktop_stats_active_engine", liveEngineId.uppercase(Locale.ROOT)),
                )
            }
        }
        error?.let { message -> item { TrafficInfoCard(message) } }
        item {
            TimeframeRow(timeframe) { selected ->
                timeframe = selected
                engineFilter = emptySet()
            }
        }
        if (stats.availableEngines.size > 1) {
            item {
                StatsEngineFilterRow(
                    engines = stats.availableEngines,
                    selected = engineFilter,
                    onToggle = { engine ->
                        engineFilter = toggleEngineFilter(engineFilter, engine)
                    },
                    onClear = { engineFilter = emptySet() },
                    clearLabel = desktopString("stats_history_filter_clear"),
                    colorForEngine = { engineColor(it, engineColors) },
                )
            }
        }
        item { SummaryRow(stats) }
        item { TrafficCounterScopeNote() }
        trafficCoverageNotes(stats)
        if (stats.chartBuckets.size >= 2) {
            item {
                TrafficLineChart(
                    stats = stats,
                    timeframe = timeframe,
                    modifier = Modifier.fillMaxWidth().height(chartHeight),
                )
            }
            item {
                StatsChartLegend(
                    engineIds = stats.chartLines.keys.filter { it != DesktopTrafficStatsModel.ALL_ENGINES },
                    showAll = stats.chartLines.size > 2,
                    allLabel = desktopString("stats_traffic_all_engines"),
                    allColor = OzeroDesktopPalette.Text,
                    textColor = OzeroDesktopPalette.Text2,
                    colorForEngine = { engineColor(it, engineColors) },
                )
            }
        }
        if (stats.engineSummaries.size > 1) item { EngineBreakdown(stats.engineSummaries) }
        item {
            SessionsHeader(
                sessions = stats.sessions,
                expanded = sessionsExpanded,
                sort = sessionSort,
                onToggle = { sessionsExpanded = !sessionsExpanded },
                onSortSelect = { sessionSort = it },
                onClear = onClearSessions,
            )
        }
        if (sessionsExpanded) {
            if (stats.sessions.isEmpty()) {
                item { TrafficInfoCard(desktopString("desktop_stats_empty_period")) }
            } else {
                items(stats.sessions, key = DesktopTrafficSession::id) { session ->
                    SessionCard(session) { onDeleteSession(session.id) }
                }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun TrafficCounterScopeNote() {
    TrafficInfoCard(
        desktopString("desktop_stats_counter_scope"),
    )
}

@Composable
private fun TimeframeRow(current: DesktopTrafficTimeframe, onSelect: (DesktopTrafficTimeframe) -> Unit) {
    StatsPeriods(DesktopTrafficTimeframe.entries, current, onSelect) {
        desktopString("stats_tf_" + it.name.lowercase())
    }
}

@Composable
private fun AdaptiveTrafficRow(
    arrangement: Arrangement.Horizontal = Arrangement.SpaceBetween,
    content: @Composable () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        if (LocalDensity.current.fontScale > 1f || maxWidth < 360.dp) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                content()
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = arrangement,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                content()
            }
        }
    }
}

@Composable
private fun SummaryRow(stats: DesktopTrafficStats) {
    val countersUnavailable = stats.sessionCount > 0 && stats.measuredSessionCount == 0
    StatsSummary(
        if (countersUnavailable) "—" else formatTrafficBytes(stats.totalRxBytes),
        if (countersUnavailable) "—" else formatTrafficBytes(stats.totalTxBytes),
        "${stats.sessionCount} ${desktopString("stats_traffic_sessions")}",
    )
}

@Composable
private fun LiveTrafficRow(receivedBytes: Long, sentBytes: Long) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            desktopString("desktop_stats_current_warp"),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
        )
        AdaptiveTrafficRow(Arrangement.spacedBy(12.dp)) {
            Text("↓ ${formatTrafficBytes(receivedBytes)}", color = OzeroDesktopPalette.Aqua)
            Text("↑ ${formatTrafficBytes(sentBytes)}", color = OzeroDesktopPalette.Amber)
        }
    }
}

@Composable
private fun TrafficLineChart(
    stats: DesktopTrafficStats,
    timeframe: DesktopTrafficTimeframe,
    modifier: Modifier = Modifier,
) {
    val niceMax = niceMaximum(stats.chartLines.values.flatten().maxOrNull()?.toDouble() ?: 0.0)
    val largeText = LocalDensity.current.fontScale > 1f
    val axes = if (largeText) 3 else 5
    StatsTrafficChart(
        data = StatsChartData(
            bucketCount = stats.chartBuckets.size,
            lines = stats.chartLines,
            maximum = niceMax.toFloat(),
            axisSteps = axes,
            axisLabels = (axes downTo 0).map { formatTrafficBytes((niceMax * it / axes).toLong()) },
            bucketLabels = visibleChartLabels(chartLabels(stats.chartBuckets, timeframe), largeText),
            colors = stats.chartLines.keys.associateWith { engine ->
                if (engine == DesktopTrafficStatsModel.ALL_ENGINES) OzeroDesktopPalette.Text else engineColor(engine)
            },
            axisColor = OzeroDesktopPalette.Text3,
        ),
        modifier = modifier,
    )
}

@Composable
private fun EngineBreakdown(summaries: List<DesktopTrafficEngineSummary>) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            summaries.forEachIndexed { index, summary ->
                if (index > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp), color = OzeroDesktopPalette.Line)
                AdaptiveTrafficRow {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(Modifier.size(8.dp), CircleShape, engineColor(summary.engineId), content = {})
                        Text(summary.engineId, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            "↓ ${formatTrafficBytes(summary.rxBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroDesktopPalette.Aqua,
                        )
                        Text(
                            "↑ ${formatTrafficBytes(summary.txBytes)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroDesktopPalette.Amber,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionsHeader(
    sessions: List<DesktopTrafficSession>,
    expanded: Boolean,
    sort: DesktopSessionSort,
    onToggle: () -> Unit,
    onSortSelect: (DesktopSessionSort) -> Unit,
    onClear: () -> Unit,
) {
    var showClearConfirm by remember { mutableStateOf(false) }
    AdaptiveTrafficRow {
        TextButton(onClick = onToggle, colors = desktopSurfaceTextButtonColors()) {
            Text(
                "${if (expanded) "⌃" else "⌄"} ${desktopString("stats_history_title")}" +
                    "${if (sessions.isNotEmpty()) " (${sessions.size})" else ""}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (sessions.isNotEmpty()) {
                    TextButton(onClick = {
                        showClearConfirm = true
                    }, colors = desktopSurfaceTextButtonColors()) {
                        Text(desktopString("stats_history_clear_confirm"), color = OzeroDesktopPalette.StateDanger)
                    }
                }
                SessionSortMenu(sort, onSortSelect)
            }
        }
    }
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(desktopString("stats_history_clear_title")) },
            text = { Text(desktopString("stats_history_clear_message")) },
            confirmButton = {
                TextButton(onClick = {
                    showClearConfirm = false
                    onClear()
                }) {
                    Text(desktopString("stats_history_clear_confirm"), color = OzeroDesktopPalette.StateDanger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text(desktopString("stats_history_clear_cancel")) }
            },
        )
    }
}

@Composable
private fun SessionSortMenu(current: DesktopSessionSort, onSelect: (DesktopSessionSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { expanded = true }, colors = desktopSurfaceTextButtonColors()) {
            Text("↕ ${desktopString("stats_history_sort_cd")}")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DesktopSessionSort.entries.forEach { sort ->
                DropdownMenuItem(
                    text = { Text("${if (sort == current) "✓ " else "    "}${sortLabel(sort)}") },
                    onClick = {
                        onSelect(sort)
                        expanded = false
                    },
                )
            }
        }
    }
}

@Composable
private fun SessionCard(session: DesktopTrafficSession, onDelete: () -> Unit) {
    val date =
        remember(session.startedAt) {
            SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(session.startedAt))
        }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Ink2),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "$date · ${session.engineId} · ${formatDuration(session.durationMs)}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                val rx = session.rxBytes
                val tx = session.txBytes
                val traffic = if (rx != null && tx != null) {
                    "↓ ${formatTrafficBytes(rx)}   ↑ ${formatTrafficBytes(tx)}"
                } else {
                    desktopString("desktop_stats_no_session_counters")
                }
                Text(traffic, style = MaterialTheme.typography.bodySmall, color = OzeroDesktopPalette.Text2)
                if (session.status == DesktopSessionStatus.FAILED) {
                    Text(
                        desktopString("desktop_stats_session_failed"),
                        style = MaterialTheme.typography.labelSmall,
                        color = OzeroDesktopPalette.Amber,
                    )
                }
            }
            TextButton(
                onClick = onDelete,
                modifier = Modifier.testTag("desktop-traffic-session-delete-${session.id}"),
                colors = desktopSurfaceTextButtonColors(),
            ) {
                Text("×", color = OzeroDesktopPalette.StateDanger)
            }
        }
    }
}

@Composable
private fun TrafficInfoCard(message: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = OzeroDesktopPalette.Ink2),
        border = BorderStroke(1.dp, OzeroDesktopPalette.GlassEdge),
    ) {
        Text(
            message,
            modifier = Modifier.padding(16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = OzeroDesktopPalette.Text2,
        )
    }
}

@Composable
private fun engineColor(engineId: String): Color {
    return engineColor(engineId, OzeroDesktopPalette.EngineChartColors)
}

private fun engineColor(engineId: String, engineColors: List<Color>): Color {
    val index = ENGINE_ORDER.indexOfFirst { it.equals(engineId, ignoreCase = true) }
        .takeIf { it >= 0 } ?: engineId.hashCode().and(0x7FFFFFFF).rem(engineColors.size)
    return engineColors[index % engineColors.size]
}

internal fun chartLabels(buckets: List<Long>, timeframe: DesktopTrafficTimeframe): List<String> {
    if (buckets.isEmpty()) return emptyList()
    val indices = if (buckets.size <= 5) buckets.indices.toList() else (0..4).map { it * (buckets.lastIndex) / 4 }
    val pattern = when (timeframe) {
        DesktopTrafficTimeframe.DAY -> "HH:mm"
        DesktopTrafficTimeframe.WEEK, DesktopTrafficTimeframe.MONTH -> "dd.MM"
        DesktopTrafficTimeframe.YEAR, DesktopTrafficTimeframe.ALL -> "MM.yy"
    }
    val format = SimpleDateFormat(pattern, Locale.getDefault())
    return indices.map { format.format(Date(buckets[it])) }
}

internal fun niceMaximum(value: Double): Double {
    if (value <= 0.0) return 0.0
    val power = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(value)))
    val scaled = value / power
    val step = when {
        scaled <= 1.0 -> 1.0
        scaled <= 2.0 -> 2.0
        scaled <= 5.0 -> 5.0
        else -> 10.0
    }
    return step * power
}

@Composable
private fun sortLabel(sort: DesktopSessionSort): String = when (sort) {
    DesktopSessionSort.TIME_DESC -> desktopString("stats_history_sort_time_desc")
    DesktopSessionSort.TIME_ASC -> desktopString("stats_history_sort_time_asc")
    DesktopSessionSort.TRAFFIC_DESC -> desktopString("stats_history_sort_traffic_desc")
    DesktopSessionSort.DURATION_DESC -> desktopString("stats_history_sort_duration_desc")
}

internal fun formatTrafficBytes(value: Long): String {
    if (value < 1024L) return "$value B"
    val units = listOf("KiB", "MiB", "GiB", "TiB")
    var amount = value.toDouble()
    for (unit in units) {
        amount /= 1024.0
        if (amount < 1024.0) return "%.1f %s".format(Locale.ROOT, amount, unit)
    }
    return "%.1f PiB".format(Locale.ROOT, amount / 1024.0)
}

private fun formatDuration(valueMs: Long): String {
    val seconds = valueMs.coerceAtLeast(0L) / 1_000L
    val hours = seconds / 3_600L
    val minutes = (seconds % 3_600L) / 60L
    val remainder = seconds % 60L
    return if (hours >
        0L
    ) {
        "%02d:%02d:%02d".format(hours, minutes, remainder)
    } else {
        "%02d:%02d".format(minutes, remainder)
    }
}

private fun LazyListScope.trafficCoverageNotes(stats: DesktopTrafficStats) {
    if (stats.measuredSessionCount == 0) {
        item {
            TrafficInfoCard(
                if (stats.sessionCount == 0) {
                    desktopString("desktop_stats_no_history")
                } else {
                    desktopString("desktop_stats_no_measured", stats.sessionCount)
                },
            )
        }
    } else if (stats.measuredSessionCount < stats.sessionCount) {
        item {
            TrafficInfoCard(
                desktopString("desktop_stats_partial_measured", stats.measuredSessionCount, stats.sessionCount),
            )
        }
    }
}

private fun toggleEngineFilter(current: Set<String>, engine: String): Set<String> =
    current.toMutableSet().apply { if (!add(engine)) remove(engine) }

internal fun visibleChartLabels(labels: List<String>, largeText: Boolean): List<String> =
    if (largeText && labels.size > 3) {
        listOf(labels.first(), labels[labels.lastIndex / 2], labels.last())
    } else {
        labels
    }
