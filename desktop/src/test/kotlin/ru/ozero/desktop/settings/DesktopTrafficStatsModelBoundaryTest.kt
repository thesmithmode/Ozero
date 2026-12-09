package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopTrafficStatsModelBoundaryTest {
    @Test
    fun `sorts completed sessions by every supported statistic`() {
        val sessions = listOf(
            session("short", startedAt = 1L, durationMs = 5L, rxBytes = null, txBytes = null),
            session("long", startedAt = 2L, durationMs = 100L, rxBytes = 2L, txBytes = 1L),
            session("fast", startedAt = 3L, durationMs = 20L, rxBytes = 50L, txBytes = 1L),
        )

        assertEquals(listOf("fast", "long", "short"), build(sessions, DesktopSessionSort.TIME_DESC).sessions.ids())
        assertEquals(listOf("short", "long", "fast"), build(sessions, DesktopSessionSort.TIME_ASC).sessions.ids())
        assertEquals(listOf("fast", "long", "short"), build(sessions, DesktopSessionSort.TRAFFIC_DESC).sessions.ids())
        assertEquals(listOf("long", "fast", "short"), build(sessions, DesktopSessionSort.DURATION_DESC).sessions.ids())
    }

    @Test
    fun `empty chart has no buckets or engine lines`() {
        assertEquals(
            emptyList<Long>() to emptyMap<String, List<Long>>(),
            DesktopTrafficStatsModel.buildChart(emptyList(), DesktopTrafficTimeframe.ALL, nowMs = 0L),
        )
    }

    @Test
    fun `all time chart caps bucket count and skips out of range or unmeasured samples`() {
        val monthMs = 30L * 24 * 60 * 60 * 1_000
        val newest = monthMs * 1_500
        val chart = DesktopTrafficStatsModel.buildChart(
            sessions = listOf(
                session("old", startedAt = 0L, rxBytes = 1L, txBytes = 1L),
                session("missing-rx", startedAt = newest, rxBytes = null, txBytes = 5L),
                session("missing-tx", startedAt = newest, rxBytes = 7L, txBytes = null),
                session("latest", startedAt = newest, rxBytes = 3L, txBytes = 4L),
            ),
            timeframe = DesktopTrafficTimeframe.ALL,
            nowMs = newest,
        )

        assertEquals(1_200, chart.first.size)
        assertEquals(newest, chart.first.last())
        assertEquals(newest - monthMs * 1_199, chart.first.first())
        assertEquals(7L, chart.second.getValue(DesktopTrafficStatsModel.ALL_ENGINES).last())
        assertEquals(listOf(7L), chart.second.getValue("test-engine").filter { it != 0L })
        assertEquals(setOf(DesktopTrafficStatsModel.ALL_ENGINES, "test-engine"), chart.second.keys)
    }

    @Test
    fun `byte totals and chart totals saturate instead of overflowing`() {
        val sessions = listOf(
            session("max", startedAt = 1L, rxBytes = Long.MAX_VALUE, txBytes = Long.MAX_VALUE),
            session("extra", startedAt = 1L, rxBytes = 1L, txBytes = 2L),
        )

        val stats = build(sessions, DesktopSessionSort.TRAFFIC_DESC)
        val bucket = stats.chartLines.getValue(DesktopTrafficStatsModel.ALL_ENGINES).lastIndex

        assertEquals(Long.MAX_VALUE, stats.totalRxBytes)
        assertEquals(Long.MAX_VALUE, stats.totalTxBytes)
        assertEquals(Long.MAX_VALUE, stats.chartLines.getValue(DesktopTrafficStatsModel.ALL_ENGINES)[bucket])
        assertEquals(Long.MAX_VALUE, stats.chartLines.getValue("test-engine")[bucket])
    }

    private fun build(sessions: List<DesktopTrafficSession>, sort: DesktopSessionSort) =
        DesktopTrafficStatsModel.build(
            allSessions = sessions,
            timeframe = DesktopTrafficTimeframe.ALL,
            sort = sort,
            nowMs = 10_000L,
        )

    private fun List<DesktopTrafficSession>.ids() = map(DesktopTrafficSession::id)

    private fun session(
        id: String,
        startedAt: Long,
        durationMs: Long = 1L,
        rxBytes: Long?,
        txBytes: Long?,
    ) = DesktopTrafficSession(
        id = id,
        engineId = "test-engine",
        startedAt = startedAt,
        endedAt = startedAt + 1L,
        rxBytes = rxBytes,
        txBytes = txBytes,
        durationMs = durationMs,
        status = DesktopSessionStatus.DISCONNECTED,
    )
}
