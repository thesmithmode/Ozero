package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.SessionStatsDao
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsRollingWindowTest : TrafficStatsViewModelFixture() {
    @Test
    fun boundedHistoryUsesCurrentTimeWhenCompletedSessionsChange() = runTest {
        val openedAt = 1_800_000_900_000L
        val day = requireNotNull(TrafficTimeframe.DAY.periodMs)
        var now = openedAt
        val stored = object : SessionStatsDao by dao {
            override fun observeFrom(since: Long) = dao.flow.map { rows ->
                rows.filter { it.endedAt != null && it.startedAt >= since }
            }
        }
        val model = TrafficStatsViewModel(stored) { now }
        model.setTimeframe(TrafficTimeframe.DAY)
        val expiring = sample(1L, "WARP", openedAt - day + 90_000L, rxBytes = 100L, txBytes = 0L)
        val recent = sample(2L, "OPERA", openedAt - day + 120_000L, rxBytes = 30L, txBytes = 0L)
        dao.flow.value = listOf(expiring, recent)
        advanceUntilIdle()
        assertEquals(listOf(2L, 1L), model.sessions.value.map { it.id })
        assertEquals(130L, model.summary.value.totalRx)
        assertEquals(130L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())

        now += 120_000L
        val latest = sample(4L, "OPERA", now - 10_000L, rxBytes = 7L, txBytes = 0L)
        dao.flow.value = dao.flow.value + latest
        advanceUntilIdle()
        assertEquals(listOf(4L, 2L), model.sessions.value.map { it.id })
        assertEquals(listOf("OPERA"), model.availableEngines.value)
        assertEquals(37L, model.summary.value.totalRx)
        assertEquals(37L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())

        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        assertEquals(setOf(1L, 2L, 4L), model.sessions.value.map { it.id }.toSet())
        assertEquals(137L, model.summary.value.totalRx)
    }

    @Test
    fun clockCorrectionKeepsFutureDatedHistoryOutOfBoundedViewsButNotAllHistory() = runTest {
        val now = System.currentTimeMillis()
        val past = sample(2L, "OPERA", now - 60_000L, rxBytes = 30L, txBytes = 0L)
        val ahead = sample(3L, "WARP", now + 3_600_000L, rxBytes = 200L, txBytes = 0L)
        dao.flow.value = listOf(past, ahead)
        val model = vm()
        advanceUntilIdle()
        assertEquals(listOf(2L), model.sessions.value.map { it.id })
        assertEquals(listOf("OPERA"), model.availableEngines.value)
        assertEquals(30L, model.summary.value.totalRx)
        assertEquals(30L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        assertEquals(listOf(3L, 2L), model.sessions.value.map { it.id })
        assertEquals(230L, model.summary.value.totalRx)
    }
}
