package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsViewModelBoundaryTest : TrafficStatsViewModelFixture() {
    @Test
    fun filteredTrafficSortAppliesBeforeDrilldownLimit() = runTest {
        val now = 1_800_000_000_000L
        dao.flow.value = (1..205).map { id ->
            sample(id.toLong(), engineId = "a", startedAt = now - id * 1_000L, rxBytes = id.toLong(), txBytes = 0)
        } + sample(206, engineId = "b", startedAt = now - 1_000L, rxBytes = 10_000, txBytes = 0)
        val model = TrafficStatsViewModel(dao) { now }
        model.setTimeframe(TrafficTimeframe.ALL)
        model.toggleEngineFilter("a")
        model.setSessionSort(SessionSort.TRAFFIC_DESC)
        runCurrent()

        assertEquals((205L downTo 6L).toList(), model.sessions.value.map { it.id })
        assertEquals(205, model.summary.value.sessionCount)
        assertEquals((1L..205L).sum(), model.summary.value.totalRx)

        model.deleteSession(205)
        runCurrent()
        assertEquals((204L downTo 5L).toList(), model.sessions.value.map { it.id })
        assertEquals(204, model.summary.value.sessionCount)
        assertEquals((1L..204L).sum(), model.summary.value.totalRx)
    }

    @Test
    fun sessionAtPeriodBoundaryExpiresOneMillisecondLater() = runTest {
        val now = 1_800_000_000_000L
        val period = requireNotNull(TrafficTimeframe.DAY.periodMs)
        dao.flow.value = listOf(
            sample(1, startedAt = now - period - 1, rxBytes = 100, txBytes = 0),
            sample(2, startedAt = now - period, rxBytes = 20, txBytes = 0),
            sample(3, startedAt = now, rxBytes = 30, txBytes = 0),
        )
        val model = TrafficStatsViewModel(dao) { now + testScheduler.currentTime }
        model.setTimeframe(TrafficTimeframe.DAY)
        model.setHistoryActive(true)
        runCurrent()
        assertEquals(listOf(3L, 2L), model.sessions.value.map { it.id })
        assertEquals(50L, model.summary.value.totalRx)
        assertEquals(50L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())

        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(3L), model.sessions.value.map { it.id })
        assertEquals(30L, model.summary.value.totalRx)
        assertEquals(30L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        model.setHistoryActive(false)
        runCurrent()
    }

    @Test
    fun backwardClockCorrectionRequeriesEarlierHistoryWindow() = runTest {
        var now = 1_800_000_000_000L
        val period = requireNotNull(TrafficTimeframe.DAY.periodMs)
        dao.flow.value = listOf(
            sample(1, startedAt = now - period - 1_000L, rxBytes = 10, txBytes = 0),
            sample(2, startedAt = now - period, rxBytes = 20, txBytes = 0),
            sample(3, startedAt = now - 1_000L, rxBytes = 30, txBytes = 0),
        )
        val model = TrafficStatsViewModel(dao) { now }
        model.setTimeframe(TrafficTimeframe.DAY)
        model.setHistoryActive(true)
        try {
            runCurrent()
            assertEquals(now - period, dao.lastObserveFromSince)
            assertEquals(listOf(3L, 2L), model.sessions.value.map { it.id })
            assertEquals(50L, model.summary.value.totalRx)

            now -= 2_000L
            advanceTimeBy(1)
            runCurrent()
            assertEquals(now - period, dao.lastObserveFromSince)
            assertEquals(listOf(2L, 1L), model.sessions.value.map { it.id })
            assertEquals(30L, model.summary.value.totalRx)
            assertEquals(30L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        } finally {
            model.setHistoryActive(false)
            runCurrent()
        }
    }

    @Test
    fun historyBoundaryIgnoresUnrepresentableExpiry() {
        val now = Long.MAX_VALUE - 100L
        val period = 1_000L
        val overflowExpiry = now - 1L
        val finiteExpiry = now - period + 1L
        assertEquals(now + 3L, nextTrafficHistoryBoundary(sequenceOf(overflowExpiry), now, period, 10L))
        assertEquals(now + 2L, nextTrafficHistoryBoundary(sequenceOf(overflowExpiry, finiteExpiry), now, period, 10L))
    }
}
