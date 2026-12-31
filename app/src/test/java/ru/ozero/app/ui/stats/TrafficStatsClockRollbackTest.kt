package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.SessionStatsDao
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsClockRollbackTest : TrafficStatsViewModelFixture() {
    @Test
    fun collectingVisibleStateControlsClockRefreshAcrossMultipleCollectors() = runTest {
        val start = 1_800_000_000_000L
        val bucket = TrafficTimeframe.DAY.bucketMs
        dao.flow.value = listOf(sample(1, startedAt = start - 1_000L))
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setTimeframe(TrafficTimeframe.DAY)
        val first = backgroundScope.launch { model.visibleScreenState.collect {} }
        val second = backgroundScope.launch { model.visibleScreenState.collect {} }
        runCurrent()
        val initialBucket = model.chartData.value.buckets.first()
        first.cancel()
        runCurrent()
        advanceTimeBy(bucket - start % bucket)
        runCurrent()
        assertEquals(initialBucket + bucket, model.chartData.value.buckets.first())
        second.cancel()
        runCurrent()
        advanceTimeBy(bucket)
        runCurrent()
        assertEquals(initialBucket + bucket, model.chartData.value.buckets.first())
        val resumed = backgroundScope.launch { model.visibleScreenState.collect {} }
        runCurrent()
        assertEquals(initialBucket + 2 * bucket, model.chartData.value.buckets.first())
        resumed.cancel()
        runCurrent()
    }

    @Test
    fun emptyWindowFindsOlderRowsAfterClockRollbackWithoutDatabaseEmission() = runTest {
        val start = 1_800_000_000_000L
        val period = requireNotNull(TrafficTimeframe.DAY.periodMs)
        val bucket = TrafficTimeframe.DAY.bucketMs
        var correction = 0L
        val older = sample(1, startedAt = start - period - 1_000L)
        dao.flow.value = listOf(older)
        val store = object : SessionStatsDao by dao {
            override fun observeFrom(since: Long) = dao.flow.map { rows -> rows.filter { it.startedAt >= since } }
        }
        val model = TrafficStatsViewModel(store) { start + testScheduler.currentTime + correction }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()
        assertEquals(emptyList(), model.sessions.value)
        correction = -bucket - 2_000L
        advanceTimeBy(bucket - start % bucket)
        runCurrent()
        assertEquals(listOf(older.id), model.sessions.value.map { it.id })
        model.setHistoryActive(false)
        runCurrent()
    }

    @Test
    fun stoppingHistoryCancelsClockRefresh() = runTest {
        val start = 1_800_000_000_000L
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()
        model.setHistoryActive(false)
        runCurrent()
        advanceUntilIdle()
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun chartAxisAdvancesAtSegmentBoundaryWithoutDatabaseEmission() = runTest {
        val start = 1_800_000_000_000L
        val bucket = TrafficTimeframe.DAY.bucketMs
        dao.flow.value = listOf(sample(1, startedAt = start - 1_000L))
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()
        val firstBucket = model.chartData.value.buckets.first()
        advanceTimeBy(bucket - start % bucket)
        runCurrent()
        assertEquals(firstBucket + bucket, model.chartData.value.buckets.first())
        model.setHistoryActive(false)
        runCurrent()
    }

    @Test
    fun oldRowsLeaveTheWindowWithoutAnotherDatabaseEmission() = runTest {
        val start = 1_800_000_000_000L
        val period = requireNotNull(TrafficTimeframe.DAY.periodMs)
        val expiring = sample(1, startedAt = start - period + 5_000L, rxBytes = 10L, txBytes = 0L)
        val retained = sample(2, startedAt = start - 1_000L, rxBytes = 20L, txBytes = 0L)
        dao.flow.value = listOf(expiring, retained)
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()
        assertEquals(listOf(2L, 1L), model.sessions.value.map { it.id })
        advanceTimeBy(5_001L)
        runCurrent()
        assertEquals(listOf(2L), model.sessions.value.map { it.id })
        assertEquals(20L, model.summary.value.totalRx)
        assertEquals(20L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        model.setHistoryActive(false)
        runCurrent()
    }

    @Test
    fun emptyWindowDoesNotScheduleARefresh() = runTest {
        val now = 1_800_000_000_000L
        val model = TrafficStatsViewModel(dao) { now }
        model.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()
        assertEquals(emptyList(), model.sessions.value)
        assertEquals(0L, testScheduler.currentTime)
    }

    @Test
    fun futureRowsAppearAtTheirBoundaryWithoutAnotherDatabaseEmission() = runTest {
        val start = 1_800_000_000_000L
        val past = sample(1, startedAt = start - 1_000L, rxBytes = 10L, txBytes = 0L)
        val future = sample(2, startedAt = start + 5_000L, rxBytes = 20L, txBytes = 0L)
        dao.flow.value = listOf(past, future)
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()
        assertEquals(listOf(1L), model.sessions.value.map { it.id })
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(listOf(2L, 1L), model.sessions.value.map { it.id })
        assertEquals(30L, model.summary.value.totalRx)
        assertEquals(30L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        model.setHistoryActive(false)
        runCurrent()
    }

    @Test
    fun fixedClockDoesNotRepeatedlyScheduleFutureRows() = runTest {
        val now = 1_800_000_000_000L
        dao.flow.value = listOf(sample(1, startedAt = now + 5_000L))
        val model = TrafficStatsViewModel(dao) { now }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()
        assertEquals(emptyList(), model.sessions.value)
        assertEquals(5_000L, testScheduler.currentTime)
    }

    @Test
    fun clearingHistoryCancelsPendingFutureRowRefresh() = runTest {
        val start = 1_800_000_000_000L
        dao.flow.value = listOf(sample(1, startedAt = start + 5_000L))
        val model = TrafficStatsViewModel(dao) { start + testScheduler.currentTime }
        model.setHistoryActive(true)
        model.setTimeframe(TrafficTimeframe.DAY)
        runCurrent()
        model.clearSessions()
        runCurrent()
        assertEquals(1, dao.clearCompletedCalls)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(emptyList(), model.sessions.value)
        assertEquals(0, model.summary.value.sessionCount)
        model.setHistoryActive(false)
        runCurrent()
    }

    @Test
    fun backwardClockChangeReloadsNewlyVisibleHistoryOnceAndReleasesTheOldQuery() = runTest {
        val openedAt = 1_800_000_900_000L
        val day = requireNotNull(TrafficTimeframe.DAY.periodMs)
        var now = openedAt
        val queried = mutableListOf<Long>()
        val closed = mutableListOf<Long>()
        val stored = object : SessionStatsDao by dao {
            override fun observeFrom(since: Long) = dao.flow.map { rows ->
                rows.filter { it.endedAt != null && it.startedAt >= since }
            }.onCompletion { closed += since }.also { queried += since }
        }
        val model = TrafficStatsViewModel(stored) { now }
        model.setTimeframe(TrafficTimeframe.DAY)
        val older = sample(1L, "WARP", openedAt - day - 1_800_000L, rxBytes = 100L, txBytes = 0L)
        val recent = sample(2L, "OPERA", openedAt - 7_200_000L, rxBytes = 30L, txBytes = 0L)
        dao.flow.value = listOf(older, recent)
        advanceUntilIdle()
        assertEquals(listOf(2L), model.sessions.value.map { it.id })
        assertEquals(listOf(openedAt - day), queried)

        now -= 3_600_000L
        val afterRollback = sample(3L, "OPERA", now - 10_000L, rxBytes = 7L, txBytes = 0L)
        dao.flow.value = listOf(older, recent, afterRollback)
        advanceUntilIdle()
        assertEquals(listOf(3L, 2L, 1L), model.sessions.value.map { it.id })
        assertEquals(137L, model.summary.value.totalRx)
        assertEquals(137L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        assertEquals(listOf(openedAt - day, now - day), queried)
        assertEquals(listOf(openedAt - day), closed)

        now += 120_000L
        dao.flow.value = listOf(older, recent, afterRollback.copy(rxBytes = 8L))
        advanceUntilIdle()
        assertEquals(138L, model.summary.value.totalRx)
        assertEquals(2, queried.size)
        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        assertEquals(queried, closed)
    }
}
