package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopTrafficStatsModelTest {
    @Test
    fun `timeframe engine filter sort and summaries use only completed sessions with measured traffic`() {
        val now = 2_000_000_000_000L
        val sessions = listOf(
            session("1", "WARP", now - 1_000L, 100L, 40L),
            session("legacy", "tgwss", now - 1_000L, 300L, 200L),
            session("2", "FPTN", now - 2L * 86_400_000L, 200L, 90L),
            session("3", "WARP", now - 45L * 86_400_000L, null, null),
            DesktopTrafficSession("4", "WARP", now - 1_000L, null, null, null, 0L, DesktopSessionStatus.RUNNING),
        )

        val week = DesktopTrafficStatsModel.build(
            allSessions = sessions,
            timeframe = DesktopTrafficTimeframe.DAY,
            engineFilter = emptySet(),
            sort = DesktopSessionSort.TIME_ASC,
            nowMs = now,
        )
        val allWarp = DesktopTrafficStatsModel.build(
            allSessions = sessions,
            timeframe = DesktopTrafficTimeframe.ALL,
            engineFilter = setOf("WARP"),
            sort = DesktopSessionSort.TRAFFIC_DESC,
            nowMs = now,
        )

        assertEquals(listOf("WARP"), week.availableEngines)
        assertEquals(listOf("1"), week.sessions.map(DesktopTrafficSession::id))
        assertEquals(100L, week.totalRxBytes)
        assertEquals(40L, week.totalTxBytes)
        assertEquals(1, week.measuredSessionCount)
        assertEquals(1, week.sessionCount)
        assertEquals(listOf("1", "3"), allWarp.sessions.map(DesktopTrafficSession::id))
        assertEquals(1, allWarp.measuredSessionCount)
    }

    @Test
    fun `chart buckets aggregate rx and tx per engine and all line`() {
        val now = 2_000_000_000_000L
        val sessions = listOf(
            session("1", "WARP", now - 3_600_000L, 80L, 20L),
            session("2", "WARP", now - 3_500_000L, 10L, 0L),
            session("3", "FPTN", now - 3_600_000L, 2L, 3L),
        )

        val stats = DesktopTrafficStatsModel.build(
            sessions,
            DesktopTrafficTimeframe.DAY,
            nowMs = now,
        )

        val index = stats.chartBuckets.indexOf((now - 3_600_000L) / 3_600_000L * 3_600_000L)
        assertTrue(index >= 0)
        assertEquals(115L, stats.chartLines.getValue(DesktopTrafficStatsModel.ALL_ENGINES)[index])
        assertEquals(110L, stats.chartLines.getValue("WARP")[index])
        assertEquals(5L, stats.chartLines.getValue("FPTN")[index])
    }

    @Test
    fun `drilldown limit preserves total session count`() {
        val now = 2_000_000_000_000L
        val sessions = (0..DesktopTrafficStatsModel.DRILLDOWN_LIMIT).map { index ->
            session(
                id = index.toString(),
                engine = if (index % 2 == 0) "WARP" else "FPTN",
                startedAt = now - index,
                rx = if (index == 0) null else index.toLong(),
                tx = if (index == 0) null else 0L,
            ).copy(durationMs = index.toLong())
        }

        val result = DesktopTrafficStatsModel.build(
            sessions,
            DesktopTrafficTimeframe.ALL,
            nowMs = now,
        )

        assertEquals(201, result.totalSessionCount)
        assertEquals(200, result.sessions.size)
        assertEquals("0", result.sessions.first().id)
    }

    @Test
    fun `partial counters are not measured traffic`() {
        val partial = session("partial", "WARP", 1_000L, 500L, null)

        val stats = DesktopTrafficStatsModel.build(
            listOf(partial),
            DesktopTrafficTimeframe.ALL,
            nowMs = 2_000L,
        )

        assertTrue(!partial.hasTraffic)
        assertEquals(0, stats.measuredSessionCount)
        assertEquals(0L, stats.totalRxBytes)
        assertEquals(0L, stats.totalTxBytes)
        assertTrue(stats.engineSummaries.isEmpty())
        assertTrue(stats.chartBuckets.isEmpty())
    }

    @Test
    fun `all history chart caps at twelve hundred monthly buckets`() {
        val monthMs = 30L * 24L * 3_600_000L
        val sessions = (0..1_199).map { index ->
            session(index.toString(), "WARP", index * monthMs, 1L, 0L)
        }

        val chart = DesktopTrafficStatsModel.buildChart(sessions, DesktopTrafficTimeframe.ALL, nowMs = 0L)

        assertEquals(1_200, chart.first.size)
        assertEquals(0L, chart.first.first())
        assertEquals(1_199L * monthMs, chart.first.last())
        val allLine = chart.second.getValue(DesktopTrafficStatsModel.ALL_ENGINES)
        assertEquals(1_200, allLine.size)
        assertEquals(1L, allLine.first())
        assertEquals(1L, allLine.last())
    }

    @Test
    fun `chart ignores sessions before the fixed timeframe begins`() {
        val now = 2_000_000_000_000L
        val outsidePeriod = listOf(
            session("old", "WARP", now - 24L * 3_600_000L - 3_600_000L, 50L, 20L),
            session("future", "WARP", now + 3_600_000L, 70L, 30L),
        )

        val chart = DesktopTrafficStatsModel.buildChart(
            outsidePeriod,
            DesktopTrafficTimeframe.DAY,
            now,
        )

        assertEquals(25, chart.first.size)
        assertEquals(Math.floorDiv(now, 3_600_000L) * 3_600_000L, chart.first.last())
        assertEquals(0L, chart.second.getValue(DesktopTrafficStatsModel.ALL_ENGINES).sum())
    }

    private fun session(id: String, engine: String, startedAt: Long, rx: Long?, tx: Long?) =
        DesktopTrafficSession(
            id = id,
            engineId = engine,
            startedAt = startedAt,
            endedAt = startedAt + 1_000L,
            rxBytes = rx,
            txBytes = tx,
            durationMs = 1_000L,
            status = DesktopSessionStatus.DISCONNECTED,
        )
}
