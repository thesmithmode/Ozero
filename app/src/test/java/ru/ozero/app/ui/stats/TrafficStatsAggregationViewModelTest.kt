package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import java.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsAggregationViewModelTest : TrafficStatsViewModelFixture() {
    @Test
    fun `summary sums rx and tx across all sessions`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, rxBytes = 100L, txBytes = 50L, durationMs = 1000L),
            sample(2L, rxBytes = 200L, txBytes = 80L, durationMs = 2000L),
        )
        advanceUntilIdle()
        assertEquals(300L, vm.summary.value.totalRx)
        assertEquals(130L, vm.summary.value.totalTx)
        assertEquals(2, vm.summary.value.sessionCount)
        assertEquals(3000L, vm.summary.value.totalDurationMs)
    }

    @Test
    fun `ALL history bounds chart but retains every session and total after clock changes`() = runTest {
        val frame = TrafficTimeframe.ALL
        val step = frame.bucketMs
        val old = Instant.parse("1970-01-01T00:00:00Z").toEpochMilli()
        val latest = Instant.parse("2090-01-01T00:00:00Z").toEpochMilli()
        val last = latest / step * step
        dao.flow.value = listOf(
            sample(1L, engineId = "warp", startedAt = old, rxBytes = 5, txBytes = 0),
            sample(2L, startedAt = last - step, rxBytes = 8, txBytes = 0),
            sample(3L, startedAt = latest, rxBytes = 13, txBytes = 0),
        )
        val vm = vm()
        vm.setTimeframe(frame)
        advanceUntilIdle()

        val chart = vm.chartData.value
        assertEquals(1_200, chart.buckets.size)
        assertEquals(last - 1_199 * step, chart.buckets.first())
        assertEquals(last, chart.buckets.last())
        assertEquals(listOf(8L, 13L), chart.lines.getValue(ENGINE_ID_ALL).takeLast(2))
        assertEquals(setOf(ENGINE_ID_ALL, "byedpi"), chart.lines.keys)
        assertEquals(21L, chart.lines.getValue(ENGINE_ID_ALL).sum())
        assertEquals(26L, vm.summary.value.totalRx)
        assertEquals(3, vm.summary.value.sessionCount)
        assertEquals(listOf(3L, 2L, 1L), vm.sessions.value.map { it.id })
        assertEquals(setOf("byedpi", "warp"), vm.availableEngines.value.toSet())
    }

    @Test
    fun `summary reflects active engine filter`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 50L),
            sample(2L, engineId = "warp", rxBytes = 200L, txBytes = 80L),
        )
        vm.toggleEngineFilter("byedpi")
        advanceUntilIdle()
        assertEquals(100L, vm.summary.value.totalRx)
        assertEquals(50L, vm.summary.value.totalTx)
        assertEquals(1, vm.summary.value.sessionCount)
    }

    @Test
    fun `empty sessions produce zero summary`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(TrafficSummary(0L, 0L, 0, 0L), vm.summary.value)
    }

    @Test
    fun `groups sessions by engineId with correct totals`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 20L),
            sample(2L, engineId = "warp", rxBytes = 300L, txBytes = 50L),
            sample(3L, engineId = "byedpi", rxBytes = 50L, txBytes = 10L),
        )
        advanceUntilIdle()
        val summaries = vm.engineSummaries.value
        assertEquals(2, summaries.size)
        val byedpi = summaries.first { it.engineId == "byedpi" }
        assertEquals(150L, byedpi.rx)
        assertEquals(30L, byedpi.tx)
        assertEquals(2, byedpi.sessionCount)
        val warp = summaries.first { it.engineId == "warp" }
        assertEquals(300L, warp.rx)
    }

    @Test
    fun `engine summaries sorted by total traffic descending`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 0L),
            sample(2L, engineId = "warp", rxBytes = 500L, txBytes = 0L),
        )
        advanceUntilIdle()
        assertEquals("warp", vm.engineSummaries.value.first().engineId)
    }

    @Test
    fun `single engine produces one summary entry`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi"),
            sample(2L, engineId = "byedpi"),
        )
        advanceUntilIdle()
        assertEquals(1, vm.engineSummaries.value.size)
    }

    @Test
    fun `empty sessions produce empty chart`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(TrafficChartData.Empty, vm.chartData.value)
    }

    @Test
    fun `chart lines include ENGINE_ID_ALL key`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 50L, startedAt = now - 1_000L),
        )
        advanceUntilIdle()
        assertTrue(vm.chartData.value.lines.containsKey(ENGINE_ID_ALL))
    }

    @Test
    fun `chart lines include one entry per unique engine`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, startedAt = now - 1_000L),
            sample(2L, engineId = "warp", rxBytes = 200L, startedAt = now - 2_000L),
        )
        advanceUntilIdle()
        val lines = vm.chartData.value.lines
        assertTrue(lines.containsKey("byedpi"))
        assertTrue(lines.containsKey("warp"))
    }

    @Test
    fun `all line equals sum of per-engine lines at each bucket`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        val bucketMs = TrafficTimeframe.WEEK.bucketMs
        val now = (System.currentTimeMillis() / bucketMs) * bucketMs
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, txBytes = 10L, startedAt = now - 1_000L),
            sample(2L, engineId = "warp", rxBytes = 200L, txBytes = 20L, startedAt = now - 2_000L),
        )
        advanceUntilIdle()
        val data = vm.chartData.value
        if (data.buckets.isEmpty()) return@runTest
        val allLine = data.lines[ENGINE_ID_ALL] ?: return@runTest
        val byedpiLine = data.lines["byedpi"] ?: LongArray(allLine.size).asList()
        val warpLine = data.lines["warp"] ?: LongArray(allLine.size).asList()
        allLine.forEachIndexed { i, total ->
            assertEquals(byedpiLine[i] + warpLine[i], total)
        }
    }

    @Test
    fun `single session produces non-empty bucket list`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
        advanceUntilIdle()
        assertTrue(vm.chartData.value.buckets.isNotEmpty())
    }

    @Test
    fun `DAY chart spans full timeframe buckets for sparse sessions`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.setTimeframe(TrafficTimeframe.DAY)
        dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
        advanceUntilIdle()
        assertTrue(vm.chartData.value.buckets.size >= 24)
    }

    @Test
    fun `WEEK chart spans full timeframe buckets for sparse sessions`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
        advanceUntilIdle()
        assertTrue(vm.chartData.value.buckets.size >= 7)
    }

    @Test
    fun `ALL chart has at least two buckets for single sparse session`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.setTimeframe(TrafficTimeframe.ALL)
        dao.flow.value = listOf(sample(1L, rxBytes = 500L, startedAt = System.currentTimeMillis() - 1_000L))
        advanceUntilIdle()
        assertTrue(vm.chartData.value.buckets.size >= 2)
    }

    @Test
    fun `chart respects engine filter`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi", rxBytes = 100L, startedAt = now - 1_000L),
            sample(2L, engineId = "warp", rxBytes = 200L, startedAt = now - 2_000L),
        )
        vm.toggleEngineFilter("byedpi")
        advanceUntilIdle()
        val lines = vm.chartData.value.lines
        assertFalse(lines.containsKey("warp"), "filtered-out engine must not appear in chart")
    }
}
