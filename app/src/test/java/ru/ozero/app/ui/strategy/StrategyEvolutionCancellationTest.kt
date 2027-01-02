package ru.ozero.app.ui.strategy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class StrategyEvolutionCancellationTest : StrategyViewModelFixture() {
    @Test
    fun stoppingDuringFirstProbePreservesPinsAndAllowsANewScanToFinish() = runTest(dispatcher) {
        assets = FakeAssetSource(listOf("-K"), defaultSites())
        settingsStore.stored = StrategyTestSettings(
            evolutionMode = true,
            evolutionMaxGenerations = 1,
            evolutionPopulationSize = 3,
            evolutionEliteCount = 1,
        )
        val original = listOf(SavedStrategy("one", "-K", isPinned = true))
        savedStore.save(original)
        var started = 0
        var completed = 0
        probe.beforeProbe = { started++ }
        probe.afterProbe = { completed++ }
        probe.delayMs = 500L
        val vm = newVm()
        advanceUntilIdle()
        savedStore.failWrites = true

        vm.onStart()
        runCurrent()
        assertTrue(started > 0)
        assertTrue(vm.isRunning.value)
        vm.onStop()
        advanceUntilIdle()

        assertFalse(vm.isRunning.value)
        assertEquals(0, completed)
        assertEquals(0, savedStore.failedWrites)
        assertEquals(original, savedStore.load())
        assertEquals(original, vm.savedStrategies.value)
        assertNull(vm.runSummary.value)

        savedStore.failWrites = false
        probe.delayMs = 0L
        vm.onStart()
        advanceUntilIdle()

        assertTrue(completed > 0)
        val state = assertNotNull(vm.evolutionState.value)
        assertEquals(EvolutionUiPhase.Finished, state.phase)
        assertEquals(1.0, state.bestSuccessRate)
        assertFalse(vm.isRunning.value)
        assertTrue(savedStore.load().any { it.command == "-K" && it.isPinned })
        assertEquals(savedStore.load(), vm.savedStrategies.value)
    }
}
