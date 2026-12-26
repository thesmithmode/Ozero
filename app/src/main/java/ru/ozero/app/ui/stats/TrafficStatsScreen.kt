package ru.ozero.app.ui.stats

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
    val chartHeight = if (LocalDensity.current.fontScale > 1f) 216.dp else 180.dp

    Scaffold(
        modifier = Modifier.testTag(TrafficStatsTestTags.ROOT),
        snackbarHost = snackbarHost,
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
        TrafficStatsList(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp),
        ) {
            item {
                TimeframeRow(
                    current = state.timeframe,
                    onSelect = callbacks.onTimeframeSelect,
                )
            }
            if (state.availableEngines.size > 1 || state.engineFilter.isNotEmpty()) {
                item {
                    StatsEngineFilterRow(
                        engines = (state.availableEngines + state.engineFilter).distinct().sorted(),
                        selected = state.engineFilter,
                        onToggle = callbacks.onEngineToggle,
                        onClear = callbacks.onEngineClear,
                        clearLabel = stringResource(R.string.stats_history_filter_clear),
                        colorForEngine = ::engineLineColor,
                    )
                }
            }
            item {
                SummaryRow(summary = state.summary)
            }
            if (state.chartData.buckets.size >= 2) {
                item {
                    TrafficLineChart(
                        data = state.chartData,
                        timeframe = state.timeframe,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(chartHeight)
                            .testTag(TrafficStatsTestTags.CHART),
                    )
                }
                item {
                    StatsChartLegend(
                        engineIds = state.chartData.lines.keys
                            .filter { it != ENGINE_ID_ALL }
                            .sorted(),
                        showAll = state.chartData.lines.size > 2,
                        allLabel = stringResource(R.string.stats_traffic_all_engines),
                        allColor = ALL_LINE_COLOR,
                        textColor = OzeroPalette.Text2,
                        colorForEngine = ::engineLineColor,
                    )
                }
            }
            if (state.engineSummaries.size > 1) {
                item {
                    EngineBreakdown(engineSummaries = state.engineSummaries)
                }
            }
            item {
                SessionsDrillDownHeader(
                    sessions = state.sessions,
                    expanded = state.sessionsExpanded,
                    sort = state.sessionSort,
                    onToggle = { callbacks.onSessionsExpandedChange(!state.sessionsExpanded) },
                    onSortSelect = callbacks.onSessionSortSelect,
                    onClearSessions = callbacks.onClearSessions,
                )
            }
            if (state.sessionsExpanded) {
                items(state.sessions, key = { it.id }) { session ->
                    SessionCard(
                        session = session,
                        onDelete = { callbacks.onDeleteSession(session.id) },
                    )
                }
            }
            item { Spacer(modifier = Modifier.height(16.dp)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeframeRow(
    current: TrafficTimeframe,
    onSelect: (TrafficTimeframe) -> Unit,
) {
    StatsPeriods(TrafficTimeframe.entries, current, onSelect) { stringResource(it.labelRes) }
}


@Composable
private fun SummaryRow(summary: TrafficSummary) {
    StatsSummary(
        BytesFormatter.humanReadable(summary.totalRx),
        BytesFormatter.humanReadable(summary.totalTx),
        "${summary.sessionCount} ${stringResource(R.string.stats_traffic_sessions)}",
    )
}

@Composable
private fun TrafficLineChart(
    data: TrafficChartData,
    timeframe: TrafficTimeframe,
    modifier: Modifier = Modifier,
) {
    val largeText = LocalDensity.current.fontScale > 1f
    val axisSteps = if (largeText) LARGE_TEXT_CHART_AXIS_STEPS else CHART_AXIS_STEPS
    val niceMax = remember(data) {
        chartNiceMax(data.lines.values.flatten().maxOrNull()?.toFloat() ?: 0f)
    }
    val axisLabels = remember(niceMax, axisSteps) {
        chartAxisLabels(niceMax, axisSteps).map(BytesFormatter::humanReadable)
    }
    val bucketLabels = remember(data.buckets, timeframe) { buildBucketLabels(data.buckets, timeframe) }
    StatsTrafficChart(
        data = StatsChartData(
            bucketCount = data.buckets.size,
            lines = data.lines,
            maximum = niceMax,
            axisSteps = axisSteps,
            axisLabels = axisLabels,
            bucketLabels = displayBucketLabels(bucketLabels, largeText),
            colors = data.lines.keys.associateWith { engineId ->
                if (engineId == ENGINE_ID_ALL) ALL_LINE_COLOR else engineLineColor(engineId)
            },
            axisColor = OzeroPalette.Text3,
        ),
        modifier = modifier,
    )
}

private fun displayBucketLabels(bucketLabels: List<String>, largeText: Boolean): List<String> =
    if (largeText && bucketLabels.size > 3) {
        listOf(bucketLabels.first(), bucketLabels[bucketLabels.lastIndex / 2], bucketLabels.last())
    } else {
        bucketLabels
    }

@Composable
private fun EngineBreakdown(engineSummaries: List<EngineSummary>) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            engineSummaries.forEachIndexed { index, es ->
                if (index > 0) {
                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 6.dp),
                        color = OzeroPalette.Line,
                    )
                }
                val engineLabel: @Composable () -> Unit = {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            modifier = Modifier.size(8.dp),
                            shape = CircleShape,
                            color = engineLineColor(es.engineId),
                            content = {},
                        )
                        Text(
                            text = es.engineId,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                val trafficValues: @Composable () -> Unit = {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(
                            text = "↓ ${BytesFormatter.humanReadable(es.rx)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroPalette.Aqua,
                        )
                        Text(
                            text = "↑ ${BytesFormatter.humanReadable(es.tx)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = OzeroPalette.Amber,
                        )
                    }
                }
                if (LocalDensity.current.fontScale > 1f) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        engineLabel()
                        trafficValues()
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        engineLabel()
                        trafficValues()
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionsDrillDownHeader(
    sessions: List<SessionStatsEntity>,
    expanded: Boolean,
    sort: SessionSort,
    onToggle: () -> Unit,
    onSortSelect: (SessionSort) -> Unit,
    onClearSessions: () -> Unit,
) {
    var showClearConfirm by remember { mutableStateOf(false) }
    val title: @Composable () -> Unit = {
        TextButton(onClick = onToggle) {
            Icon(
                imageVector = if (expanded) {
                    Icons.Filled.KeyboardArrowUp
                } else {
                    Icons.Filled.KeyboardArrowDown
                },
                contentDescription = null,
                modifier = Modifier.size(18.dp),
            )
            Spacer(modifier = Modifier.width(4.dp))
            Text(
                text = stringResource(R.string.stats_traffic_sessions) +
                    if (sessions.isNotEmpty()) " (${sessions.size})" else "",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
    val actions: @Composable () -> Unit = {
        if (expanded) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (sessions.isNotEmpty()) {
                    IconButton(
                        onClick = { showClearConfirm = true },
                        modifier = Modifier.testTag("clear_sessions"),
                    ) {
                        Icon(
                            Icons.Filled.Delete,
                            contentDescription = stringResource(R.string.stats_history_clear_cd),
                        )
                    }
                }
                SessionSortMenu(current = sort, onSelect = onSortSelect)
            }
        }
    }
    if (LocalDensity.current.fontScale > 1f) {
        Column(modifier = Modifier.fillMaxWidth()) {
            title()
            actions()
        }
    } else {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            title()
            actions()
        }
    }
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text(stringResource(R.string.stats_history_clear_title)) },
            text = { Text(stringResource(R.string.stats_history_clear_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearSessions()
                    },
                    colors = ButtonDefaults.textButtonColors(contentColor = OzeroPalette.StateDanger),
                ) {
                    Text(stringResource(R.string.stats_history_clear_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text(stringResource(R.string.stats_history_clear_cancel))
                }
            },
        )
    }
}

@Composable
private fun SessionSortMenu(current: SessionSort, onSelect: (SessionSort) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val sortContentDescription = stringResource(R.string.stats_history_sort_cd)
    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier
                .testTag("sort_menu")
                .semantics { contentDescription = sortContentDescription },
        ) {
            Text("↕", style = MaterialTheme.typography.bodySmall)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            listOf(
                SessionSort.TIME_DESC to R.string.stats_history_sort_time_desc,
                SessionSort.TIME_ASC to R.string.stats_history_sort_time_asc,
                SessionSort.TRAFFIC_DESC to R.string.stats_history_sort_traffic_desc,
                SessionSort.DURATION_DESC to R.string.stats_history_sort_duration_desc,
            ).forEach { (sort, labelRes) ->
                DropdownMenuItem(
                    text = {
                        Text((if (sort == current) "✓ " else "    ") + stringResource(labelRes))
                    },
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
private fun SessionCard(
    session: SessionStatsEntity,
    onDelete: () -> Unit,
) {
    val dateFormat = remember { SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()) }
    val started = dateFormat.format(Date(session.startedAt))
    val durationStr = BytesFormatter.durationHms(session.durationMs)
    val rxStr = BytesFormatter.humanReadable(session.rxBytes)
    val txStr = BytesFormatter.humanReadable(session.txBytes)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("session_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "$started · ${session.engineId} · $durationStr",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = stringResource(R.string.stats_history_traffic, rxStr, txStr),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            IconButton(
                onClick = onDelete,
                modifier = Modifier.testTag("delete_session_${session.id}"),
            ) {
                Icon(
                    Icons.Filled.Delete,
                    contentDescription = stringResource(R.string.stats_history_delete_cd),
                    tint = OzeroPalette.StateDanger,
                )
            }
        }
    }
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
