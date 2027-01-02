package ru.ozero.app.ui.strategy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class StrategyScanRestartTest : StrategyViewModelFixture() {
    @Test
    fun cancelledScanRestartsWithTheNewActiveDomainList() = runTest(dispatcher) {
        assets = FakeAssetSource(listOf("--strategy"), listOf("old.example"))
        probe.delayMs = 10_000L
        val visited = mutableListOf<String>()
        probe.successFor = { site, _ ->
            visited += site
            true
        }
        val vm = newVm(sites = listOf("old.example"))
        advanceUntilIdle()

        vm.onStart()
        runCurrent()
        assertTrue(vm.isRunning.value)
        vm.onStop()
        runCurrent()
        assertFalse(vm.isRunning.value)
        assertTrue(visited.isEmpty())

        vm.onToggleDomainList("test")
        vm.onAddDomainList("New", listOf("new.example"))
        advanceUntilIdle()
        probe.delayMs = 0L
        vm.onStart()
        advanceUntilIdle()

        assertFalse(vm.isRunning.value)
        assertEquals(listOf("new.example"), visited)
        val result = vm.strategies.value.single()
        assertTrue(result.isCompleted)
        assertEquals(1, result.successCount)
        assertEquals(1, result.totalRequests)
    }
}
