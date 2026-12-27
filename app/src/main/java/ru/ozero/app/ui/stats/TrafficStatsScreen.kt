package ru.ozero.app.ui.stats

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.ozero.app.R
import ru.ozero.app.ui.components.chartAxisLabels
import ru.ozero.app.ui.components.chartNiceMax
import ru.ozero.app.ui.theme.OzeroPalette
import ru.ozero.commonvpn.BytesFormatter
import ru.ozero.corestorage.entity.SessionStatsEntity
import ru.ozero.enginescore.EngineId
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val ENGINE_LINE_PALETTE = listOf(
    OzeroPalette.Aqua,
    OzeroPalette.Amber,
    OzeroPalette.Violet,
    OzeroPalette.Teal,
    OzeroPalette.StateConnected,
    OzeroPalette.StateDanger,
)
private val ALL_LINE_COLOR = OzeroPalette.Text

internal data class TrafficStatsScreenState(
    val timeframe: TrafficTimeframe,
    val engineFilter: Set<String>,
    val availableEngines: List<String>,
    val summary: TrafficSummary,
    val engineSummaries: List<EngineSummary>,
    val chartData: TrafficChartData,
    val sessions: List<SessionStatsEntity>,
    val sessionsExpanded: Boolean,
    val sessionSort: SessionSort,
)

internal data class TrafficStatsScreenCallbacks(
    val onBack: () -> Unit,
    val onTimeframeSelect: (TrafficTimeframe) -> Unit,
    val onEngineToggle: (String) -> Unit,
    val onEngineClear: () -> Unit,
    val onSessionsExpandedChange: (Boolean) -> Unit,
    val onSessionSortSelect: (SessionSort) -> Unit,
    val onClearSessions: () -> Unit,
    val onDeleteSession: (Long) -> Unit,
)

private fun engineLineColor(engineId: String): Color {
    val idx = EngineId.entries.indexOfFirst {
        it.name.equals(engineId, ignoreCase = true)
    }.takeIf { it >= 0 } ?: engineId.hashCode().and(0x7FFFFFFF).rem(ENGINE_LINE_PALETTE.size)
    return ENGINE_LINE_PALETTE[idx % ENGINE_LINE_PALETTE.size]
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrafficStatsScreen(
    onBack: () -> Unit,
    viewModel: TrafficStatsViewModel = hiltViewModel(),
) {
    val timeframe by viewModel.timeframe.collectAsStateWithLifecycle()
    val engineFilter by viewModel.engineFilter.collectAsStateWithLifecycle()
    val availableEngines by viewModel.availableEngines.collectAsStateWithLifecycle()
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    val engineSummaries by viewModel.engineSummaries.collectAsStateWithLifecycle()
    val chartData by viewModel.chartData.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val sessionsExpanded by viewModel.sessionsExpanded.collectAsStateWithLifecycle()
    val sessionSort by viewModel.sessionSort.collectAsStateWithLifecycle()
    val historyMutationFailure by viewModel.historyMutationFailure.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val historyFailureMessage = stringResource(R.string.stats_history_write_failed)
    LaunchedEffect(historyMutationFailure?.id) {
        val failure = historyMutationFailure ?: return@LaunchedEffect
        snackbar.showSnackbar(historyFailureMessage, duration = SnackbarDuration.Long)
        viewModel.dismissHistoryMutationFailure(failure.id)
    }

    TrafficStatsScreenContent(
        state = TrafficStatsScreenState(
            timeframe = timeframe,
            engineFilter = engineFilter,
            availableEngines = availableEngines,
            summary = summary,
            engineSummaries = engineSummaries,
            chartData = chartData,
            sessions = sessions,
            sessionsExpanded = sessionsExpanded,
            sessionSort = sessionSort,
        ),
        callbacks = TrafficStatsScreenCallbacks(
            onBack = onBack,
            onTimeframeSelect = viewModel::setTimeframe,
            onEngineToggle = viewModel::toggleEngineFilter,
            onEngineClear = viewModel::clearEngineFilter,
            onSessionsExpandedChange = viewModel::setSessionsExpanded,
            onSessionSortSelect = viewModel::setSessionSort,
            onClearSessions = viewModel::clearSessions,
            onDeleteSession = viewModel::deleteSession,
        ),
        snackbarHost = { SnackbarHost(snackbar) },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TrafficStatsScreenContent(
    state: TrafficStatsScreenState,
    callbacks: TrafficStatsScreenCallbacks,
    snackbarHost: @Composable () -> Unit = {},
) {
    BackHandler(onBack = callbacks.onBack)
    val dateFormat = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }
    val chart = if (state.chartData.buckets.size >= 2) trafficChartData(state.chartData, state.timeframe) else null
    val labels = TrafficStatsLabels(
        clearFilter = stringResource(R.string.stats_history_filter_clear),
        allEngines = stringResource(R.string.stats_traffic_all_engines),
        sessions = stringResource(R.string.stats_traffic_sessions),
        clearDescription = stringResource(R.string.stats_history_clear_cd),
        clearTitle = stringResource(R.string.stats_history_clear_title),
        clearMessage = stringResource(R.string.stats_history_clear_message),
        clearConfirm = stringResource(R.string.stats_history_clear_confirm),
        clearCancel = stringResource(R.string.stats_history_clear_cancel),
        sortDescription = stringResource(R.string.stats_history_sort_cd),
        deleteDescription = stringResource(R.string.stats_history_delete_cd),
    )
    val sessionItems = state.sessions.map { session ->
        TrafficStatsSessionItem(
            id = session.id.toString(),
            title = "${dateFormat.format(Date(session.startedAt))} · ${session.engineId} · " +
                BytesFormatter.durationHms(session.durationMs),
            traffic = stringResource(
                R.string.stats_history_traffic,
                BytesFormatter.humanReadable(session.rxBytes), BytesFormatter.humanReadable(session.txBytes),
            ),
        )
    }
    Scaffold(
        modifier = Modifier.testTag(TrafficStatsTestTags.ROOT), snackbarHost = snackbarHost,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.stats_traffic_title)) },
                navigationIcon = {
                    IconButton(onClick = callbacks.onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
            )
        },
    ) { padding ->
        SharedTrafficStatsScreen(
            periods = TrafficTimeframe.entries, period = state.timeframe,
            periodLabel = { stringResource(it.labelRes) }, onPeriod = callbacks.onTimeframeSelect,
            engines = state.availableEngines, selectedEngines = state.engineFilter,
            onEngine = callbacks.onEngineToggle, onClearEngines = callbacks.onEngineClear,
            colorForEngine = ::engineLineColor,
            received = BytesFormatter.humanReadable(state.summary.totalRx),
            sent = BytesFormatter.humanReadable(state.summary.totalTx),
            sessionCountText = "${state.summary.sessionCount} ${labels.sessions}",
            chart = chart,
            engineSummaries = state.engineSummaries.map {
                TrafficStatsEngineItem(
                    it.engineId, BytesFormatter.humanReadable(it.rx), BytesFormatter.humanReadable(it.tx),
                )
            },
            sessions = sessionItems, sessionsExpanded = state.sessionsExpanded,
            onToggleSessions = { callbacks.onSessionsExpandedChange(!state.sessionsExpanded) },
            sorts = SessionSort.entries, sort = state.sessionSort,
            sortLabel = { sort ->
                stringResource(
                    when (sort) {
                        SessionSort.TIME_DESC -> R.string.stats_history_sort_time_desc
                        SessionSort.TIME_ASC -> R.string.stats_history_sort_time_asc
                        SessionSort.TRAFFIC_DESC -> R.string.stats_history_sort_traffic_desc
                        SessionSort.DURATION_DESC -> R.string.stats_history_sort_duration_desc
                    },
                )
            },
            onSort = callbacks.onSessionSortSelect, onClearSessions = callbacks.onClearSessions,
            onDeleteSession = { callbacks.onDeleteSession(it.toLong()) }, labels = labels,
            modifier = Modifier.padding(padding),
        )
    }
}

@Composable
private fun trafficChartData(data: TrafficChartData, timeframe: TrafficTimeframe): StatsChartData {
    val largeText = LocalDensity.current.fontScale > 1f
    val axisSteps = if (largeText) LARGE_TEXT_CHART_AXIS_STEPS else CHART_AXIS_STEPS
    val niceMax = remember(data) { chartNiceMax(data.lines.values.flatten().maxOrNull()?.toFloat() ?: 0f) }
    val axisLabels = remember(niceMax, axisSteps) {
        chartAxisLabels(niceMax, axisSteps).map(BytesFormatter::humanReadable)
    }
    val bucketLabels = remember(data.buckets, timeframe) { buildBucketLabels(data.buckets, timeframe) }
    val visibleLabels = if (largeText && bucketLabels.size > 3) {
        listOf(bucketLabels.first(), bucketLabels[bucketLabels.lastIndex / 2], bucketLabels.last())
    } else {
        bucketLabels
    }
    return StatsChartData(
        data.buckets.size, data.lines, niceMax, axisSteps, axisLabels, visibleLabels,
        data.lines.keys.associateWith {
            if (it == ENGINE_ID_ALL) ALL_LINE_COLOR else engineLineColor(it)
        },
        OzeroPalette.Text3,
    )
}

private fun buildBucketLabels(
    buckets: List<Long>,
    timeframe: TrafficTimeframe,
): List<String> {
    if (buckets.isEmpty()) return emptyList()
    val targetCount = 5
    val step = (buckets.size / targetCount).coerceAtLeast(1)
    val indices = (0 until buckets.size step step).take(targetCount)
    val fmt = when (timeframe) {
        TrafficTimeframe.DAY -> SimpleDateFormat("HH:mm", Locale.getDefault())
        TrafficTimeframe.WEEK, TrafficTimeframe.MONTH -> SimpleDateFormat("dd.MM", Locale.getDefault())
        TrafficTimeframe.YEAR, TrafficTimeframe.ALL -> SimpleDateFormat("MM.yy", Locale.getDefault())
    }
    return indices.map { i -> fmt.format(Date(buckets[i])) }
}

private const val CHART_AXIS_STEPS = 5
private const val LARGE_TEXT_CHART_AXIS_STEPS = 3

object TrafficStatsTestTags {
    const val ROOT = "traffic_stats"
    const val CHART = "traffic_chart"
    const val CHART_Y_AXIS = "traffic_chart_y_axis"
    const val CHART_PLOT = "traffic_chart_plot"
    const val CHART_X_AXIS = "traffic_chart_x_axis"
}
