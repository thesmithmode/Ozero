package ru.ozero.app.ui.stats

import org.junit.jupiter.api.Test
import ru.ozero.corestorage.entity.SessionStatsEntity
import kotlin.test.assertEquals

class TrafficHistoryBoundaryTest {
    private fun session(engine: String, time: Long, rx: Long, tx: Long = 0L) =
        SessionStatsEntity(engineId = engine, startedAt = time, rxBytes = rx, txBytes = tx)

    @Test
    fun boundedChartsIncludeBothEdgesAndIgnoreEnginesEntirelyOutsideTheGrid() {
        for (frame in TrafficTimeframe.entries) {
            val period = frame.periodMs ?: continue
            val step = frame.bucketMs
            val start = 100L * step
            val now = start + period
            val last = now - now % step
            val rows = listOf(
                session("old", start - 1, 100),
                session("first", start, 1, 2),
                session("first", start + step - 1, 4),
                session("next", start + step, 0, 8),
                session("first", last, 16),
                session("future", last + step, 200),
            )
            val data = TrafficStatsViewModel.buildChartData(rows.reversed(), frame, now)
            assertEquals((start..last step step).toList(), data.buckets, frame.name)
            assertEquals(setOf(ENGINE_ID_ALL, "first", "next"), data.lines.keys, frame.name)
            val total = data.lines.getValue(ENGINE_ID_ALL)
            assertEquals(listOf(7L, 8L), total.take(2))
            assertEquals(16L, total.last())
            assertEquals(31L, total.sum())
            assertEquals(23L, data.lines.getValue("first").sum())
            assertEquals(8L, data.lines.getValue("next")[1])
        }
    }

    @Test
    fun allHistoryUsesDataBoundsAndPreservesLongCountersAcrossEmptyIntervals() {
        val frame = TrafficTimeframe.ALL
        val step = frame.bucketMs
        val large = 1L shl 34
        val rows = listOf(
            session("a", 5 * step + 1, large),
            session("b", 2 * step, 0, large),
            session("a", 3 * step - 1, 1),
        )
        val data = TrafficStatsViewModel.buildChartData(rows, frame, 100 * step)
        assertEquals(listOf(2 * step, 3 * step, 4 * step, 5 * step), data.buckets)
        assertEquals(listOf(large + 1, 0L, 0L, large), data.lines.getValue(ENGINE_ID_ALL))
        assertEquals(listOf(1L, 0L, 0L, large), data.lines.getValue("a"))
        assertEquals(listOf(large, 0L, 0L, 0L), data.lines.getValue("b"))
        assertEquals(data, TrafficStatsViewModel.buildChartData(rows.reversed(), frame, 200 * step))
    }

    @Test
    fun drillDownAndFilteredHistoryPreserveTieOrderAtInclusiveCutoff() {
        val first = session("a", 100, 8).copy(id = 9, durationMs = 5)
        val second = session("b", 100, 2, 6).copy(id = 2, durationMs = 5)
        val latest = session("b", 110, 0, 12).copy(id = 7, durationMs = 1)
        val rows = listOf(first, latest, second)
        val source = rows + first.copy(id = 1, startedAt = 99) + latest.copy(id = 4, engineId = "c")
        val filter = SessionFilter(setOf("a", "b"), periodMs = 20)
        for (sort in SessionSort.entries) {
            val expected = when (sort) {
                SessionSort.TIME_DESC, SessionSort.TRAFFIC_DESC -> listOf(latest, first, second)
                SessionSort.TIME_ASC, SessionSort.DURATION_DESC -> listOf(first, second, latest)
            }
            assertEquals(expected, applySessionFilterAndSort(source, filter, sort, nowMs = 120))
            assertEquals(expected, TrafficStatsViewModel.applySortForDrillDown(rows, sort))
        }
    }
}
