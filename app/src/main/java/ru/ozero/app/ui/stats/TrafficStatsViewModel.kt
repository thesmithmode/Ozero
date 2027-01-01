package ru.ozero.app.ui.stats

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ru.ozero.corestorage.dao.SessionStatsDao
import ru.ozero.corestorage.entity.SessionStatsEntity
import ru.ozero.enginescore.settings.LegacyEngineMigration
import javax.inject.Inject

@HiltViewModel
class TrafficStatsViewModel internal constructor(
    private val dao: SessionStatsDao,
    private val nowMs: () -> Long,
) : ViewModel() {

    @Inject
    constructor(dao: SessionStatsDao) : this(dao, System::currentTimeMillis)

    private val timeframeRef = MutableStateFlow(TrafficTimeframe.WEEK)
    private val historyRequestRef = MutableStateFlow(HistoryRequest(TrafficTimeframe.WEEK, 0L))
    private val historyActiveRef = MutableStateFlow(false)
    private val visibleCollectorsLock = Any()
    private var visibleCollectors = 0
    private val engineFilterRef = MutableStateFlow<Set<String>>(emptySet())
    private val sessionsExpandedRef = MutableStateFlow(false)
    private val sessionSortRef = MutableStateFlow(SessionSort.TIME_DESC)
    private val historyMutationFailureRef = MutableStateFlow<HistoryMutationFailure?>(null)
    private var nextHistoryFailureId = 0L

    val timeframe: StateFlow<TrafficTimeframe> = timeframeRef.asStateFlow()
    val engineFilter: StateFlow<Set<String>> = engineFilterRef.asStateFlow()
    val sessionsExpanded: StateFlow<Boolean> = sessionsExpandedRef.asStateFlow()
    val sessionSort: StateFlow<SessionSort> = sessionSortRef.asStateFlow()
    internal val historyMutationFailure = historyMutationFailureRef.asStateFlow()

    private val emptyWindow = HistoryWindow(emptyList(), TrafficTimeframe.WEEK, 0L, requestId = null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawSessions: StateFlow<HistoryWindow> =
        historyRequestRef.flatMapLatest { request ->
            request.timeframe.periodMs?.let { period -> observeWindow(request, period) }
                ?: dao.observeAll().map { rows -> HistoryWindow(rows, request.timeframe, 0L, request.id) }
        }.map { window ->
            // Keep historical totals and row ids without offering a retired engine as a filter.
            val projectedRows = window.rows.map { row ->
                if (LegacyEngineMigration.isRemoved(row.engineId.substringBefore(':'))) {
                    row.copy(engineId = "—")
                } else {
                    row
                }
            }
            window.copy(rows = projectedRows)
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyWindow,
        )

    private val initialProjection = projectHistory(emptyWindow, emptySet())

    private val historyProjection = combine(rawSessions, engineFilterRef, ::projectHistory)
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialProjection)

    private val sortedHistory = combine(historyProjection, sessionSortRef) { projection, sort ->
        projection.toScreenState(sort)
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialProjection.toScreenState(SessionSort.TIME_DESC))

    internal val screenState = combine(sortedHistory, sessionsExpandedRef) { sorted, expanded ->
        sorted.copy(sessionsExpanded = expanded)
    }.distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, initialProjection.toScreenState(SessionSort.TIME_DESC))

    internal val visibleScreenState: Flow<TrafficStatsScreenState> = flow {
        changeVisibleCollectors(1)
        try {
            emitAll(screenState)
        } finally {
            changeVisibleCollectors(-1)
        }
    }

    private fun changeVisibleCollectors(change: Int) {
        synchronized(visibleCollectorsLock) {
            visibleCollectors += change
            setHistoryActive(visibleCollectors > 0)
        }
    }

    val availableEngines: StateFlow<List<String>> = historyProjection.map { it.availableEngines }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val summary: StateFlow<TrafficSummary> = historyProjection.map { it.summary }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, initialProjection.summary)

    val engineSummaries: StateFlow<List<EngineSummary>> = historyProjection.map { it.engineSummaries }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val chartData: StateFlow<TrafficChartData> = historyProjection.map { it.chartData }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, TrafficChartData.Empty)

    val sessions: StateFlow<List<SessionStatsEntity>> = sortedHistory.map { it.sessions }
        .distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeWindow(request: HistoryRequest, period: Long): Flow<HistoryWindow> = flow {
        var since = nowMs() - period
        do {
            val queriedSince = since
            var earlierWindow = false
            emitAll(
                historyActiveRef.flatMapLatest { active ->
                    dao.observeFrom(queriedSince).map { it to nowMs() }.flatMapLatest { (rows, queriedAt) ->
                        historyClockRows(rows, queriedAt, active, period, request.timeframe.bucketMs, nowMs)
                    }
                }.transformWhile { (rows, now) ->
                    since = now - period
                    earlierWindow = since < queriedSince
                    if (!earlierWindow) {
                        emit(
                            HistoryWindow(
                                rows.filter { it.startedAt in since..now },
                                request.timeframe,
                                now,
                                request.id,
                            ),
                        )
                    }
                    !earlierWindow
                },
            )
        } while (earlierWindow)
    }

    internal fun setHistoryActive(active: Boolean) {
        historyActiveRef.value = active
    }

    fun setTimeframe(tf: TrafficTimeframe) {
        val current = historyRequestRef.value
        if (tf != current.timeframe) {
            historyRequestRef.value = HistoryRequest(tf, current.id + 1)
            timeframeRef.value = tf
        }
        engineFilterRef.value = emptySet()
    }

    fun toggleEngineFilter(engineId: String) {
        engineFilterRef.value = engineFilterRef.value.toMutableSet().also { set ->
            if (engineId in set) set.remove(engineId) else set.add(engineId)
        }
    }

    fun clearEngineFilter() {
        engineFilterRef.value = emptySet()
    }

    fun setSessionsExpanded(expanded: Boolean) {
        sessionsExpandedRef.value = expanded
    }

    fun setSessionSort(sort: SessionSort) {
        sessionSortRef.value = sort
    }

    fun deleteSession(id: Long) {
        launchHistoryMutation(HistoryMutationAction.DELETE) { dao.deleteById(id) }
    }

    fun clearSessions() {
        launchHistoryMutation(HistoryMutationAction.CLEAR) { dao.deleteCompleted() }
    }

    internal fun deleteDisplayedSession(displayed: TrafficStatsScreenState, id: Long) {
        if (displayed.historyReady && displayed.sessions.any { it.id == id }) deleteSession(id)
    }

    private fun launchHistoryMutation(
        action: HistoryMutationAction,
        mutate: suspend () -> Unit,
    ) {
        viewModelScope.launch {
            runCatching { mutate() }.onFailure { failure ->
                if (failure is CancellationException || failure !is Exception) throw failure
                historyMutationFailureRef.value = HistoryMutationFailure(++nextHistoryFailureId, action)
            }
        }
    }

    internal fun dismissHistoryMutationFailure(id: Long) {
        historyMutationFailureRef.update { failure -> failure?.takeUnless { it.id == id } }
    }

    internal companion object {
        const val DRILLDOWN_SESSION_LIMIT = 200
        private const val MAX_CHART_BUCKETS = 1_200

        fun buildChartData(
            sessions: List<SessionStatsEntity>,
            timeframe: TrafficTimeframe,
            nowMs: Long,
        ): TrafficChartData {
            if (sessions.isEmpty()) return TrafficChartData.Empty

            val bucketMs = timeframe.bucketMs
            val minTs = sessions.minOf { it.startedAt }
            val maxTs = sessions.maxOf { it.startedAt }
            val firstIndex = (timeframe.periodMs?.let { nowMs - it } ?: minTs) / bucketMs
            val lastIndex = (timeframe.periodMs?.let { nowMs } ?: maxTs) / bucketMs
            val span = lastIndex - firstIndex + 1L
            val count = span.coerceIn(2L, MAX_CHART_BUCKETS.toLong()).toInt()
            val requestedStart = if (span > MAX_CHART_BUCKETS) lastIndex - count + 1L else firstIndex
            // Keep the chart grid bounded like Desktop without limiting history rows or totals.
            val startIndex = requestedStart.coerceAtMost(Long.MAX_VALUE / bucketMs - (count - 1L))
            val buckets = List(count) { (startIndex + it) * bucketMs }

            val bucketIndex: Map<Long, Int> = buckets.withIndex().associate { (i, b) -> b to i }

            val perEngine = mutableMapOf<String, LongArray>()
            val allLine = LongArray(buckets.size)

            for (session in sessions) {
                val b = (session.startedAt / bucketMs) * bucketMs
                val idx = bucketIndex[b] ?: continue
                val total = session.rxBytes + session.txBytes
                allLine[idx] += total
                perEngine.getOrPut(session.engineId) { LongArray(buckets.size) }[idx] += total
            }

            val lines = mutableMapOf<String, List<Long>>()
            lines[ENGINE_ID_ALL] = allLine.asList()
            perEngine.forEach { (id, arr) -> lines[id] = arr.asList() }

            return TrafficChartData(buckets = buckets, lines = lines)
        }

        fun applySortForDrillDown(
            sessions: List<SessionStatsEntity>,
            sort: SessionSort,
        ): List<SessionStatsEntity> = when (sort) {
            SessionSort.TIME_DESC -> sessions.sortedByDescending { it.startedAt }
            SessionSort.TIME_ASC -> sessions.sortedBy { it.startedAt }
            SessionSort.TRAFFIC_DESC -> sessions.sortedByDescending { it.rxBytes + it.txBytes }
            SessionSort.DURATION_DESC -> sessions.sortedByDescending { it.durationMs }
        }
    }
}

private fun historyClockRows(
    rows: List<SessionStatsEntity>,
    queriedAt: Long,
    active: Boolean,
    period: Long,
    segment: Long,
    nowMs: () -> Long,
): Flow<Pair<List<SessionStatsEntity>, Long>> = flow {
    var now = queriedAt
    emit(rows to now)
    if (active) {
        while (true) {
            val next = nextHistoryBoundary(rows, now, period, segment)
            delay(next - now)
            val updated = nowMs()
            if (updated == now) break
            now = updated
            emit(rows to now)
        }
    }
}

private fun nextHistoryBoundary(rows: List<SessionStatsEntity>, now: Long, period: Long, segment: Long): Long {
    val nextSegment = now + segment - Math.floorMod(now, segment)
    val nextRow = rows.mapNotNull { row ->
        when {
            row.startedAt > now -> row.startedAt
            row.startedAt >= now - period && row.startedAt < Long.MAX_VALUE - period -> row.startedAt + period + 1
            else -> null
        }
    }.minOrNull()
    return if (nextRow == null) nextSegment else minOf(nextRow, nextSegment)
}

// The grid and totals use the same completed-query clock even if the hour changes before UI delivery.
private data class HistoryRequest(val timeframe: TrafficTimeframe, val id: Long)

private data class HistoryWindow(
    val rows: List<SessionStatsEntity>,
    val timeframe: TrafficTimeframe,
    val asOfMs: Long,
    val requestId: Long?,
)

private data class HistoryProjection(
    val window: HistoryWindow,
    val engineFilter: Set<String>,
    val rows: List<SessionStatsEntity>,
    val availableEngines: List<String>,
    val summary: TrafficSummary,
    val engineSummaries: List<EngineSummary>,
    val chartData: TrafficChartData,
) {
    fun toScreenState(sort: SessionSort) = TrafficStatsScreenState(
        timeframe = window.timeframe,
        engineFilter = engineFilter,
        availableEngines = availableEngines,
        summary = summary,
        engineSummaries = engineSummaries,
        chartData = chartData,
        sessions = TrafficStatsViewModel.applySortForDrillDown(rows, sort)
            .take(TrafficStatsViewModel.DRILLDOWN_SESSION_LIMIT),
        sessionsExpanded = false,
        sessionSort = sort,
        historyReady = window.requestId != null,
        historyRequestId = window.requestId,
    )
}

private fun projectHistory(window: HistoryWindow, engines: Set<String>): HistoryProjection {
    val rows = if (engines.isEmpty()) window.rows else window.rows.filter { it.engineId in engines }
    return HistoryProjection(
        window = window,
        engineFilter = engines,
        rows = rows,
        availableEngines = window.rows.map { it.engineId }.distinct().sorted(),
        summary = TrafficSummary(
            rows.sumOf { it.rxBytes }, rows.sumOf { it.txBytes }, rows.size, rows.sumOf { it.durationMs },
        ),
        engineSummaries = rows.groupBy { it.engineId }.map { (engineId, group) ->
            EngineSummary(engineId, group.sumOf { it.rxBytes }, group.sumOf { it.txBytes }, group.size)
        }.sortedByDescending { it.rx + it.tx },
        chartData = TrafficStatsViewModel.buildChartData(rows, window.timeframe, window.asOfMs),
    )
}

internal enum class HistoryMutationAction { DELETE, CLEAR }

internal data class HistoryMutationFailure(val id: Long, val action: HistoryMutationAction)
