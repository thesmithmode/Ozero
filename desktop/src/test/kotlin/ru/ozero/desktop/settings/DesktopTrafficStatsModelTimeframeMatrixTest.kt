package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopTrafficStatsModelTimeframeMatrixTest {
    @Test
    fun `timeframe boundaries include exact cutoff and exclude older starts`() {
        val now = 40_000_000_000L
        val cases = listOf(
            DesktopTrafficTimeframe.DAY to 24L * 60 * 60 * 1_000,
            DesktopTrafficTimeframe.WEEK to 7L * 24 * 60 * 60 * 1_000,
            DesktopTrafficTimeframe.MONTH to 30L * 24 * 60 * 60 * 1_000,
            DesktopTrafficTimeframe.YEAR to 365L * 24 * 60 * 60 * 1_000,
            DesktopTrafficTimeframe.ALL to null,
        )

        cases.forEach { (timeframe, period) ->
            val candidates = listOfNotNull(
                session("current", now),
                session("cutoff", now - (period ?: 1L)),
                session("outside", now - (period ?: 1L) - 1L),
                session("running", now, endedAt = null, status = DesktopSessionStatus.RUNNING),
                session("not-finished", now, endedAt = null),
            )

            val result = DesktopTrafficStatsModel.build(candidates, timeframe, nowMs = now)

            assertEquals(
                if (period == null) listOf("current", "cutoff", "outside") else listOf("current", "cutoff"),
                result.sessions.map(DesktopTrafficSession::id),
                timeframe.name,
            )
            assertEquals(listOf("shared"), result.availableEngines)
        }
    }

    @Test
    fun `bounded reports and partial chart buckets agree after a wall clock correction`() {
        val now = 90_000_123_456L
        val day = DesktopTrafficTimeframe.DAY
        val start = now - requireNotNull(day.periodMs)
        val records = listOf(
            session("old", start - 1), session("first", start), session("last", now), session("future", now + 1),
        )
        val stats = DesktopTrafficStatsModel.build(records, day, nowMs = now)
        assertEquals(listOf("last", "first"), stats.sessions.map(DesktopTrafficSession::id))
        val allLine = DesktopTrafficStatsModel.ALL_ENGINES
        val chartWithoutPrefilter = DesktopTrafficStatsModel.buildChart(records, day, now).second.getValue(allLine)
        assertEquals(2L, chartWithoutPrefilter.first())
        assertEquals(2L, chartWithoutPrefilter.last())
        assertEquals(stats.totalRxBytes + stats.totalTxBytes, chartWithoutPrefilter.sum())
        assertEquals(chartWithoutPrefilter, stats.chartLines.getValue(allLine))
        // All history still shows the records as stored. A time correction never deletes them.
        assertEquals(4, DesktopTrafficStatsModel.build(records, DesktopTrafficTimeframe.ALL, nowMs = now).sessionCount)
    }

    @Test
    fun `engine selection retains unmeasured completed sessions but excludes them from totals`() {
        val sessions = listOf(
            session("warp-measured", "WARP", startedAt = 10L, rx = 20L, tx = 5L),
            session("warp-missing-rx", "WARP", startedAt = 20L, rx = null, tx = 7L),
            session("other", "FPTN", startedAt = 30L, rx = 100L, tx = 40L),
        )

        val result = DesktopTrafficStatsModel.build(
            allSessions = sessions,
            timeframe = DesktopTrafficTimeframe.ALL,
            engineFilter = setOf("WARP"),
            sort = DesktopSessionSort.TIME_ASC,
            nowMs = 100L,
        )

        assertEquals(listOf("warp-measured", "warp-missing-rx"), result.sessions.map(DesktopTrafficSession::id))
        assertEquals(2, result.totalSessionCount)
        assertEquals(1, result.measuredSessionCount)
        assertEquals(20L, result.totalRxBytes)
        assertEquals(5L, result.totalTxBytes)
        assertEquals(listOf("FPTN", "WARP"), result.availableEngines)
        assertEquals(listOf("WARP"), result.engineSummaries.map(DesktopTrafficEngineSummary::engineId))
    }

    @Test
    fun `traffic sort places unmeasured sessions after measured zero traffic and summaries sort by total`() {
        val sessions = listOf(
            session("unknown", "UNKNOWN", 1L, null, null),
            session("zero", "ZERO", 2L, 0L, 0L),
            session("alpha", "ALPHA", 3L, 4L, 3L),
            session("beta", "BETA", 4L, 10L, 0L),
        )

        val result = DesktopTrafficStatsModel.build(
            sessions,
            DesktopTrafficTimeframe.ALL,
            sort = DesktopSessionSort.TRAFFIC_DESC,
            nowMs = 100L,
        )

        assertEquals(listOf("beta", "alpha", "zero", "unknown"), result.sessions.map(DesktopTrafficSession::id))
        assertEquals(listOf("BETA", "ALPHA", "ZERO"), result.engineSummaries.map(DesktopTrafficEngineSummary::engineId))
    }

    private fun session(
        id: String,
        startedAt: Long,
        endedAt: Long? = startedAt + 1L,
        status: DesktopSessionStatus = DesktopSessionStatus.DISCONNECTED,
    ) = session(id, "shared", startedAt, 1L, 1L, endedAt, status)

    private fun session(
        id: String,
        engine: String,
        startedAt: Long,
        rx: Long?,
        tx: Long?,
        endedAt: Long? = startedAt + 1L,
        status: DesktopSessionStatus = DesktopSessionStatus.DISCONNECTED,
    ) = DesktopTrafficSession(id, engine, startedAt, endedAt, rx, tx, 1L, status)
}
