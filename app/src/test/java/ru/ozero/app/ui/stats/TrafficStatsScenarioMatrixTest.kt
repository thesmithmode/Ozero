package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsScenarioMatrixTest : TrafficStatsViewModelFixture() {
    @Test
    fun allTimeChartPlacesUnorderedSessionsInTheirOwnBucketsAndCombinesEngines() {
        val bucket = TrafficTimeframe.ALL.bucketMs
        val rows = listOf(
            sample(1, engineId = "a", startedAt = bucket * 3, rxBytes = 10, txBytes = 2),
            sample(2, engineId = "b", startedAt = bucket, rxBytes = 20, txBytes = 3),
            sample(3, engineId = "a", startedAt = bucket * 3 + 1, rxBytes = 4, txBytes = 1),
        )
        val chart = TrafficStatsViewModel.buildChartData(rows, TrafficTimeframe.ALL, bucket * 4)
        assertEquals(listOf(bucket, bucket * 2, bucket * 3), chart.buckets)
        assertEquals(listOf(23L, 0L, 17L), chart.lines.getValue(ENGINE_ID_ALL))
        assertEquals(listOf(0L, 0L, 17L), chart.lines.getValue("a"))
        assertEquals(listOf(23L, 0L, 0L), chart.lines.getValue("b"))
        assertEquals(
            TrafficChartData.Empty, TrafficStatsViewModel.buildChartData(emptyList(), TrafficTimeframe.ALL, bucket * 4),
        )
    }

    @Test
    fun filterAndDeletionUpdateTheVisibleHistoryAndResetOnPeriodChange() = runTest {
        dao.flow.value = listOf(sample(1, engineId = "a"), sample(2, engineId = "b"))
        val model = vm()
        advanceUntilIdle()
        model.toggleEngineFilter("a")
        advanceUntilIdle()
        assertEquals(listOf(1L), model.sessions.value.map { it.id })
        model.deleteSession(1)
        advanceUntilIdle()
        assertEquals(listOf(1L), dao.deletedIds)
        assertTrue(model.sessions.value.isEmpty())
        model.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        assertTrue(model.engineFilter.value.isEmpty())
        assertEquals(listOf(2L), model.sessions.value.map { it.id })
        assertFalse(model.availableEngines.value.contains("a"))
    }
}
