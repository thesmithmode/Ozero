package ru.ozero.desktop.settings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import ru.ozero.app.ui.stats.SharedTrafficStatsScreen
import ru.ozero.app.ui.stats.StatsChartData
import ru.ozero.app.ui.stats.TrafficStatsEngineItem
import ru.ozero.app.ui.stats.TrafficStatsLabels
import ru.ozero.app.ui.stats.TrafficStatsSessionItem
import ru.ozero.desktop.OzeroDesktopPalette

private val ENGINE_ORDER =
    listOf("BYEDPI", "URNETWORK", "WARP", "SINGBOX", "FPTN", "OPERA", "MASQUE", "GFVPN")

internal const val DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG = "desktop-traffic-stats-list"

@Composable
internal fun DesktopTrafficStatsScreen(
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    sessions: List<DesktopTrafficSession>,
    onBack: () -> Unit = {},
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

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(error) {
        if (error != null) snackbar.showSnackbar(error, duration = SnackbarDuration.Long)
    }

    val engineColors = OzeroDesktopPalette.EngineChartColors
    val countersUnavailable = stats.sessionCount > 0 && stats.measuredSessionCount == 0
    val dateFormat = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }
    val sessionItems = desktopSessionItems(stats.sessions, dateFormat)
    val labels = desktopTrafficStatsLabels()
    SharedTrafficStatsScreen(
        onBack = onBack,
        snackbarHostState = snackbar,
        periodLabels = DesktopTrafficTimeframe.entries.associateWith {
            desktopString("stats_tf_" + it.name.lowercase())
        },
        period = timeframe,
        onPeriod = {
            timeframe = it
            engineFilter = emptySet()
        },
        engines = stats.availableEngines, selectedEngines = engineFilter,
        onEngine = { engineFilter = toggleEngineFilter(engineFilter, it) },
        onClearEngines = { engineFilter = emptySet() }, colorForEngine = { engineColor(it, engineColors) },
        received = if (countersUnavailable) "—" else formatTrafficBytes(stats.totalRxBytes),
        sent = if (countersUnavailable) "—" else formatTrafficBytes(stats.totalTxBytes),
        sessionCountText = "${stats.sessionCount} ${labels.sessions}",
        chart = if (stats.chartBuckets.size >= 2) desktopChartData(stats, timeframe, engineColors) else null,
        engineSummaries = stats.engineSummaries.map {
            TrafficStatsEngineItem(it.engineId, formatTrafficBytes(it.rxBytes), formatTrafficBytes(it.txBytes))
        },
        sessions = sessionItems,
        sessionsExpanded = sessionsExpanded,
        onToggleSessions = { sessionsExpanded = !sessionsExpanded },
        sortLabels = DesktopSessionSort.entries.associateWith { sortLabel(it) },
        sort = sessionSort,
        onSort = { sessionSort = it },
        onClearSessions = onClearSessions, onDeleteSession = onDeleteSession, labels = labels,
        modifier = modifier,
        listTag = DESKTOP_TRAFFIC_STATS_LIST_TEST_TAG,
        listState = listState,
        deleteTagPrefix = "desktop-traffic-session-delete-",
    )
}

@Composable
private fun desktopSessionItems(
    sessions: List<DesktopTrafficSession>,
    dateFormat: SimpleDateFormat,
): List<TrafficStatsSessionItem> = sessions.map { session ->
    val rx = session.rxBytes
    val tx = session.txBytes
    TrafficStatsSessionItem(
        id = session.id,
        title = "${dateFormat.format(Date(session.startedAt))} · ${session.engineId} · " +
            formatDuration(session.durationMs),
        traffic = if (rx != null && tx != null) {
            "↓ ${formatTrafficBytes(rx)}   ↑ ${formatTrafficBytes(tx)}"
        } else {
            desktopString("desktop_stats_no_session_counters")
        },
        status = if (session.status == DesktopSessionStatus.FAILED) {
            desktopString("desktop_stats_session_failed")
        } else {
            null
        },
    )
}

@Composable
private fun desktopTrafficStatsLabels(): TrafficStatsLabels = TrafficStatsLabels(
    title = desktopString("stats_traffic_title"),
    backDescription = desktopString("settings_back"),
    clearFilter = desktopString("stats_history_filter_clear"),
    allEngines = desktopString("stats_traffic_all_engines"),
    sessions = desktopString("stats_traffic_sessions"), clearDescription = desktopString("stats_history_clear_cd"),
    clearTitle = desktopString("stats_history_clear_title"),
    clearMessage = desktopString("stats_history_clear_message"),
    clearConfirm = desktopString("stats_history_clear_confirm"),
    clearCancel = desktopString("stats_history_clear_cancel"),
    sortDescription = desktopString("stats_history_sort_cd"),
    deleteDescription = desktopString("stats_history_delete_cd"),
)

@Composable
private fun desktopChartData(
    stats: DesktopTrafficStats,
    timeframe: DesktopTrafficTimeframe,
    engineColors: List<Color>,
): StatsChartData {
    val niceMax = niceMaximum(stats.chartLines.values.flatten().maxOrNull()?.toDouble() ?: 0.0)
    val largeText = LocalDensity.current.fontScale > 1f
    val axes = if (largeText) 3 else 5
    return StatsChartData(
        bucketCount = stats.chartBuckets.size, lines = stats.chartLines, maximum = niceMax.toFloat(),
        axisSteps = axes, axisLabels = (axes downTo 0).map { formatTrafficBytes((niceMax * it / axes).toLong()) },
        bucketLabels = visibleChartLabels(chartLabels(stats.chartBuckets, timeframe), largeText),
        colors = stats.chartLines.keys.associateWith { engine ->
            if (engine == DesktopTrafficStatsModel.ALL_ENGINES) {
                OzeroDesktopPalette.Text
            } else {
                engineColor(engine, engineColors)
            }
        },
        axisColor = OzeroDesktopPalette.Text3,
    )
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

private fun toggleEngineFilter(current: Set<String>, engine: String): Set<String> =
    current.toMutableSet().apply { if (!add(engine)) remove(engine) }

internal fun visibleChartLabels(labels: List<String>, largeText: Boolean): List<String> =
    if (largeText && labels.size > 3) {
        listOf(labels.first(), labels[labels.lastIndex / 2], labels.last())
    } else {
        labels
    }
