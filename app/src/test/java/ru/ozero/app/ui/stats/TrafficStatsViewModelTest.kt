package ru.ozero.app.ui.stats

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrafficStatsViewModelTest : TrafficStatsViewModelFixture() {
    @Test
    fun `default timeframe is WEEK`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(TrafficTimeframe.WEEK, vm.timeframe.value)
    }

    @Test
    fun `initial sessions is empty`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(emptyList(), vm.sessions.value)
    }

    @Test
    fun `initial summary is all zeros`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(TrafficSummary(0L, 0L, 0, 0L), vm.summary.value)
    }

    @Test
    fun `initial sessionsExpanded is false`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertFalse(vm.sessionsExpanded.value)
    }

    @Test
    fun `setTimeframe DAY queries observeFrom with 24h window`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        val beforeCall = System.currentTimeMillis()
        vm.setTimeframe(TrafficTimeframe.DAY)
        advanceUntilIdle()
        val dayMs = 24L * 3_600_000L
        assertTrue(dao.lastObserveFromSince >= beforeCall - dayMs - 1_000L)
        assertTrue(dao.lastObserveFromSince <= beforeCall)
    }

    @Test
    fun `setTimeframe ALL uses observeAll not observeFrom`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.setTimeframe(TrafficTimeframe.ALL)
        advanceUntilIdle()
        assertTrue(dao.observeAllCalled)
    }

    @Test
    fun `setTimeframe clears engine filter`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(sample(1L, engineId = "byedpi"))
        vm.toggleEngineFilter("byedpi")
        advanceUntilIdle()
        assertTrue(vm.engineFilter.value.isNotEmpty())
        vm.setTimeframe(TrafficTimeframe.MONTH)
        advanceUntilIdle()
        assertTrue(vm.engineFilter.value.isEmpty())
    }

    @Test
    fun `toggleEngineFilter adds engine to set`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("byedpi")
        advanceUntilIdle()
        assertEquals(setOf("byedpi"), vm.engineFilter.value)
    }

    @Test
    fun `toggleEngineFilter twice removes engine`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("byedpi")
        vm.toggleEngineFilter("byedpi")
        advanceUntilIdle()
        assertTrue(vm.engineFilter.value.isEmpty())
    }

    @Test
    fun `clearEngineFilter empties the set`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("byedpi")
        vm.toggleEngineFilter("warp")
        advanceUntilIdle()
        vm.clearEngineFilter()
        advanceUntilIdle()
        assertTrue(vm.engineFilter.value.isEmpty())
    }

    @Test
    fun `engine filter restricts sessions to matching engine`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi"),
            sample(2L, engineId = "warp"),
            sample(3L, engineId = "byedpi"),
        )
        vm.toggleEngineFilter("warp")
        advanceUntilIdle()
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
    }

    @Test
    fun `retired transport sessions retain traffic and ids without advertising an obsolete engine`() = runTest {
        val vm = vm()
        dao.flow.value = listOf(sample(1L, "TGWSS"), sample(2L, "TGWSS:PROXY"), sample(3L, "WARP"))
        advanceUntilIdle()
        assertEquals(listOf("WARP", "—"), vm.availableEngines.value)
        assertEquals(300L, vm.summary.value.totalRx)
        assertEquals(setOf(1L, 2L, 3L), vm.sessions.value.map { it.id }.toSet())
        assertEquals("TGWSS", dao.flow.value.first().engineId)
    }

    @Test
    fun `no filter returns all engines`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "byedpi"),
            sample(2L, engineId = "warp"),
        )
        advanceUntilIdle()
        assertEquals(2, vm.sessions.value.size)
    }

    @Test
    fun `deleting last matching session preserves selection until explicit reset`() = runTest {
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "A", startedAt = now - 10_000L),
            sample(2L, engineId = "B", startedAt = now - 8_000L, rxBytes = 300L, txBytes = 400L),
        )
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        advanceUntilIdle()
        assertEquals(listOf(1L), vm.sessions.value.map { it.id })

        vm.deleteSession(1L)
        advanceUntilIdle()

        assertEquals(listOf("B"), vm.availableEngines.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(emptyList(), vm.sessions.value)
        assertEquals(TrafficSummary(0L, 0L, 0, 0L), vm.summary.value)
        assertEquals(TrafficChartData.Empty, vm.chartData.value)
        assertEquals(listOf(1L), dao.deletedIds)

        vm.clearEngineFilter()
        advanceUntilIdle()
        assertEquals(emptySet<String>(), vm.engineFilter.value)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
        assertEquals(TrafficSummary(300L, 400L, 1, 5_000L), vm.summary.value)
    }

    @Test
    fun `removing one selected engine preserves both choices and matching returns`() = runTest {
        val now = System.currentTimeMillis()
        val first = sample(1L, engineId = "A", startedAt = now - 15_000L)
        val second = sample(2L, engineId = "B", startedAt = now - 10_000L)
        val other = sample(3L, engineId = "C", startedAt = now - 6_000L)
        dao.flow.value = listOf(first, second, other)
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        vm.toggleEngineFilter("B")
        advanceUntilIdle()

        vm.deleteSession(1L)
        advanceUntilIdle()
        assertEquals(listOf("B", "C"), vm.availableEngines.value)
        assertEquals(setOf("A", "B"), vm.engineFilter.value)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })

        val updated = second.copy(rxBytes = 450L)
        dao.flow.value = listOf(updated, other)
        advanceUntilIdle()
        assertEquals(setOf("A", "B"), vm.engineFilter.value)
        assertEquals(listOf(2L), vm.sessions.value.map { it.id })
        assertEquals(450L, vm.summary.value.totalRx)

        dao.flow.value = listOf(updated, other, first.copy(id = 4L))
        advanceUntilIdle()
        assertEquals(setOf("A", "B"), vm.engineFilter.value)
        assertEquals(setOf(2L, 4L), vm.sessions.value.map { it.id }.toSet())
    }

    @Test
    fun `clearing completed history preserves selection for returning matching sessions`() = runTest {
        val now = System.currentTimeMillis()
        dao.flow.value = listOf(
            sample(1L, engineId = "A", startedAt = now - 10_000L),
            sample(2L, engineId = "B", startedAt = now - 8_000L),
        )
        val vm = vm()
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        advanceUntilIdle()

        vm.clearSessions()
        advanceUntilIdle()
        assertEquals(emptyList(), vm.availableEngines.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(emptyList(), vm.sessions.value)

        val other = sample(3L, engineId = "B", startedAt = now - 6_000L)
        dao.flow.value = listOf(other)
        advanceUntilIdle()
        assertEquals(emptyList(), vm.sessions.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        dao.flow.value = listOf(other, sample(4L, engineId = "A", startedAt = now - 4_000L))
        advanceUntilIdle()
        assertEquals(listOf(4L), vm.sessions.value.map { it.id })
        assertEquals(1, vm.summary.value.sessionCount)
        assertEquals(1, dao.clearCompletedCalls)
    }

    @Test
    fun `passive history refresh preserves period and filter until selected engine returns`() = runTest {
        val now = System.currentTimeMillis()
        val first = sample(1L, engineId = "A", startedAt = now - 10_000L)
        val second = sample(2L, engineId = "B", startedAt = now - 8_000L)
        dao.flow.value = listOf(first, second)
        val vm = vm()
        advanceUntilIdle()
        vm.setTimeframe(TrafficTimeframe.MONTH)
        advanceUntilIdle()
        vm.toggleEngineFilter("A")
        advanceUntilIdle()

        dao.flow.value = listOf(second)
        advanceUntilIdle()
        assertEquals(TrafficTimeframe.MONTH, vm.timeframe.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(emptyList(), vm.sessions.value)
        assertEquals(TrafficChartData.Empty, vm.chartData.value)
        dao.flow.value = emptyList()
        advanceUntilIdle()
        assertEquals(setOf("A"), vm.engineFilter.value)

        dao.flow.value = listOf(second, first.copy(id = 3L, rxBytes = 5_000L))
        advanceUntilIdle()
        assertEquals(TrafficTimeframe.MONTH, vm.timeframe.value)
        assertEquals(setOf("A"), vm.engineFilter.value)
        assertEquals(listOf(3L), vm.sessions.value.map { it.id })
        assertEquals(5_000L, vm.summary.value.totalRx)
    }

    @Test
    fun `availableEngines collects unique sorted engine ids`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        dao.flow.value = listOf(
            sample(1L, engineId = "warp"),
            sample(2L, engineId = "byedpi"),
            sample(3L, engineId = "warp"),
        )
        advanceUntilIdle()
        assertEquals(listOf("byedpi", "warp"), vm.availableEngines.value)
    }

    @Test
    fun `empty dao produces empty availableEngines`() = runTest {
        val vm = vm()
        advanceUntilIdle()
        assertEquals(emptyList(), vm.availableEngines.value)
    }
}
