package ru.ozero.desktop.settings

import ru.ozero.app.ui.stats.nextTrafficHistoryBoundary

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 24L * HOUR_MS
private const val WEEK_MS = 7L * DAY_MS
private const val MONTH_MS = 30L * DAY_MS
private const val YEAR_MS = 365L * DAY_MS

internal enum class DesktopTrafficTimeframe(val periodMs: Long?, val bucketMs: Long) {
    DAY(DAY_MS, HOUR_MS),
    WEEK(WEEK_MS, DAY_MS),
    MONTH(MONTH_MS, DAY_MS),
    YEAR(YEAR_MS, MONTH_MS),
    ALL(null, MONTH_MS),
}

internal enum class DesktopSessionSort { TIME_DESC, TIME_ASC, TRAFFIC_DESC, DURATION_DESC }
internal enum class DesktopSessionStatus { RUNNING, DISCONNECTED, FAILED }

internal data class DesktopTrafficSession(
    val id: String,
    val engineId: String,
    val startedAt: Long,
    val endedAt: Long?,
    val rxBytes: Long?,
    val txBytes: Long?,
    val durationMs: Long,
    val status: DesktopSessionStatus,
) {
    val hasTraffic: Boolean get() = rxBytes != null && txBytes != null
}

internal data class DesktopTrafficEngineSummary(
    val engineId: String,
    val rxBytes: Long,
    val txBytes: Long,
    val sessionCount: Int,
)

internal data class DesktopTrafficStats(
    val sessions: List<DesktopTrafficSession>,
    val totalSessionCount: Int,
    val availableEngines: List<String>,
    val totalRxBytes: Long,
    val totalTxBytes: Long,
    val measuredSessionCount: Int,
    val engineSummaries: List<DesktopTrafficEngineSummary>,
    val chartBuckets: List<Long>,
    val chartLines: Map<String, List<Long>>,
) {
    val sessionCount: Int get() = totalSessionCount

    companion object {
        val EMPTY = DesktopTrafficStats(emptyList(), 0, emptyList(), 0L, 0L, 0, emptyList(), emptyList(), emptyMap())
    }
}

internal object DesktopTrafficStatsModel {
    const val ALL_ENGINES = "__all__"
    const val DRILLDOWN_LIMIT = 200

    fun build(
        allSessions: List<DesktopTrafficSession>,
        timeframe: DesktopTrafficTimeframe,
        engineFilter: Set<String> = emptySet(),
        sort: DesktopSessionSort = DesktopSessionSort.TIME_DESC,
        nowMs: Long,
    ): DesktopTrafficStats {
        val cutoff = timeframe.periodMs?.let { nowMs - it }
        val inTimeframe = allSessions.asSequence()
            .filter(::isCompletedHistoryRow)
            .filter { cutoff == null || it.startedAt in cutoff..nowMs }
            .toList()
        val selected = inTimeframe.filter { engineFilter.isEmpty() || it.engineId in engineFilter }
        val measured = selected.filter(DesktopTrafficSession::hasTraffic)
        val rx = sumBytes(measured.mapNotNull(DesktopTrafficSession::rxBytes))
        val tx = sumBytes(measured.mapNotNull(DesktopTrafficSession::txBytes))
        val summaries = measured.groupBy(DesktopTrafficSession::engineId)
            .map { (engine, group) ->
                DesktopTrafficEngineSummary(
                    engineId = engine,
                    rxBytes = sumBytes(group.mapNotNull(DesktopTrafficSession::rxBytes)),
                    txBytes = sumBytes(group.mapNotNull(DesktopTrafficSession::txBytes)),
                    sessionCount = group.size,
                )
            }
            .sortedByDescending { safeAdd(it.rxBytes, it.txBytes) }

        val sorted = when (sort) {
            DesktopSessionSort.TIME_DESC -> selected.sortedByDescending(DesktopTrafficSession::startedAt)
            DesktopSessionSort.TIME_ASC -> selected.sortedBy(DesktopTrafficSession::startedAt)
            DesktopSessionSort.TRAFFIC_DESC -> selected.sortedByDescending { traffic(it) }
            DesktopSessionSort.DURATION_DESC -> selected.sortedByDescending(DesktopTrafficSession::durationMs)
        }.take(DRILLDOWN_LIMIT)

        val chart = buildChart(measured, timeframe, nowMs)
        return DesktopTrafficStats(
            sessions = sorted,
            totalSessionCount = selected.size,
            availableEngines = inTimeframe.map(DesktopTrafficSession::engineId).distinct().sorted(),
            totalRxBytes = rx,
            totalTxBytes = tx,
            measuredSessionCount = measured.size,
            engineSummaries = summaries,
            chartBuckets = chart.first,
            chartLines = chart.second,
        )
    }

    fun nextWindowBoundary(
        allSessions: List<DesktopTrafficSession>,
        timeframe: DesktopTrafficTimeframe,
        nowMs: Long,
    ): Long? {
        val period = timeframe.periodMs ?: return null
        return nextTrafficHistoryBoundary(
            allSessions.asSequence().filter(::isCompletedHistoryRow).map(DesktopTrafficSession::startedAt),
            nowMs, period, timeframe.bucketMs,
        )
    }

    private fun isCompletedHistoryRow(session: DesktopTrafficSession): Boolean =
        !removedDesktopEngine(session.engineId) &&
            session.status != DesktopSessionStatus.RUNNING &&
            session.endedAt != null

    fun buildChart(
        sessions: List<DesktopTrafficSession>,
        timeframe: DesktopTrafficTimeframe,
        nowMs: Long,
    ): Pair<List<Long>, Map<String, List<Long>>> {
        if (sessions.isEmpty()) return emptyList<Long>() to emptyMap()
        val cutoff = timeframe.periodMs?.let { nowMs - it }
        val first = cutoff?.let { floorBucket(it, timeframe.bucketMs) }
            ?: floorBucket(sessions.minOf(DesktopTrafficSession::startedAt), timeframe.bucketMs)
        val last = timeframe.periodMs?.let { floorBucket(nowMs, timeframe.bucketMs) }
            ?: floorBucket(sessions.maxOf(DesktopTrafficSession::startedAt), timeframe.bucketMs)
        val count = ((last - first) / timeframe.bucketMs + 1L).coerceIn(2L, MAX_CHART_BUCKETS.toLong()).toInt()
        val start = if (count == MAX_CHART_BUCKETS && last - first >= timeframe.bucketMs * count) {
            last - timeframe.bucketMs * (count - 1)
        } else {
            first
        }
        val buckets = List(count) { index -> start + timeframe.bucketMs * index }
        val all = LongArray(count)
        val lines = linkedMapOf<String, LongArray>()
        sessions.forEach { session ->
            // A partial first or last bucket must not admit data outside the displayed period.
            if (cutoff != null && session.startedAt !in cutoff..nowMs) return@forEach
            val bucket = floorBucket(session.startedAt, timeframe.bucketMs)
            if (bucket !in start..last) return@forEach
            val index = ((bucket - start) / timeframe.bucketMs).toInt()
            val total = safeAdd(session.rxBytes ?: return@forEach, session.txBytes ?: return@forEach)
            all[index] = safeAdd(all[index], total)
            val engine = lines.getOrPut(session.engineId) { LongArray(count) }
            engine[index] = safeAdd(engine[index], total)
        }
        val output = linkedMapOf(ALL_ENGINES to all.toList())
        lines.forEach { (key, values) -> output[key] = values.toList() }
        return buckets to output
    }

    private fun floorBucket(value: Long, width: Long): Long = Math.floorDiv(value, width) * width
    private fun traffic(session: DesktopTrafficSession): Long =
        if (session.hasTraffic) safeAdd(session.rxBytes!!, session.txBytes!!) else -1L
    private fun sumBytes(values: List<Long>): Long = values.fold(0L, ::safeAdd)
    private fun safeAdd(left: Long, right: Long): Long =
        if (right > 0L && left > Long.MAX_VALUE - right) Long.MAX_VALUE else left + right

    private const val MAX_CHART_BUCKETS = 1_200
}
