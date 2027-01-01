package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsExactBoundaryTest : TrafficStatsViewModelFixture() {
    @Test
    fun sessionAtInclusiveWindowStartExpiresOneMillisecondLater() = runTest {
        val start = 1_800_000_000_000L
        val period = requireNotNull(TrafficTimeframe.DAY.periodMs)
        val edge = sample(1, startedAt = start - period, rxBytes = 10, txBytes = 1)
        val older = sample(2, startedAt = start - period - 1, rxBytes = 100, txBytes = 0)
        val recent = sample(3, startedAt = start - 1_000, rxBytes = 20, txBytes = 2)
        dao.flow.value = listOf(edge, older, recent)
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()

        assertEquals(listOf(3L, 1L), model.sessions.value.map { it.id })
        assertEquals(30L, model.summary.value.totalRx)
        assertEquals(33L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(3L), model.sessions.value.map { it.id })
        assertEquals(20L, model.summary.value.totalRx)
        assertEquals(22L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        model.setHistoryActive(false)
        runCurrent()
    }
}
