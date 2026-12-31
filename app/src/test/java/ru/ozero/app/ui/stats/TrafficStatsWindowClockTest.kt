package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.corestorage.dao.SessionStatsDao
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsWindowClockTest : TrafficStatsViewModelFixture() {
    @Test
    fun chartAndSummaryUseTheSameQueryClockAcrossBucketBoundary() = runTest {
        val hour = TrafficTimeframe.DAY.bucketMs
        val period = requireNotNull(TrafficTimeframe.DAY.periodMs)
        val queriedAt = 1_800_000_000_000L / hour * hour + hour - 1
        var now = queriedAt
        val edge = sample(1, startedAt = queriedAt - period, rxBytes = 90, txBytes = 10)
        val stored = object : SessionStatsDao by dao {
            override fun observeFrom(since: Long) = flow {
                emit(listOf(edge).filter { it.startedAt >= since })
                now = queriedAt + 1
            }
        }
        val model = TrafficStatsViewModel(stored) { now }
        model.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()
        assertEquals(90L, model.summary.value.totalRx)
        assertEquals(100L, model.chartData.value.lines.getValue(ENGINE_ID_ALL).sum())
        assertEquals(queriedAt / hour * hour, model.chartData.value.buckets.last())
    }
}
