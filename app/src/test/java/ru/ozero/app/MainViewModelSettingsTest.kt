package ru.ozero.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelSettingsTest : MainViewModelFixture() {
    @Test
    fun trafficModeMirrorsSettingsRepository() = runTest {
        settingsRepository.emit(SettingsModel.DEFAULT.copy(trafficMode = TrafficMode.PROXY))
        advanceUntilIdle()
        assertEquals(TrafficMode.PROXY, viewModel.trafficMode.value)
    }

    @Test
    fun engineAutoPriorityMirrorsSettingsRepository() = runTest {
        val priority = listOf(EngineId.WARP, EngineId.URNETWORK, EngineId.BYEDPI)
        settingsRepository.emit(SettingsModel.DEFAULT.copy(engineAutoPriority = priority))
        advanceUntilIdle()
        assertEquals(priority, viewModel.engineAutoPriority.value)
    }

    @Test
    fun manualEngineDefaultIsNull() {
        assertNull(viewModel.manualEngine.value)
    }

    @Test
    fun manualEngineMirrorsSettingsRepository() = runTest {
        settingsRepository.emit(SettingsModel.DEFAULT.copy(manualEngine = EngineId.BYEDPI))
        advanceUntilIdle()
        assertEquals(EngineId.BYEDPI, viewModel.manualEngine.value)
    }

    @Test
    fun onManualEngineSelectForwardsToRepository() = runTest {
        viewModel.onManualEngineSelect(EngineId.BYEDPI)
        advanceUntilIdle()
        assertEquals(listOf<EngineId?>(EngineId.BYEDPI), settingsRepository.manualEngineUpdates)
    }

    @Test
    fun onManualEngineSelectMarksSwitchingDuringConnecting() = runTest {
        tunnelController.onProbing(EngineId.URNETWORK)
        tunnelController.onConnecting(EngineId.URNETWORK)
        advanceUntilIdle()

        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()

        val sw = tunnelController.switching.value
        assertEquals(
            EngineId.URNETWORK,
            sw?.from,
            "tap chip WARP во время Connecting=URnetwork → switching from URnetwork. " +
                "Регрессия 2026-05-20: chip переключался мгновенно, switching marker ставился только при " +
                "Connected, поэтому при race (chip change во время Connecting) UI показывал chip=WARP " +
                "но engine=URnetwork без жёлтой кнопки.",
        )
        assertEquals(EngineId.WARP, sw?.to, "switching.to=WARP — целевой engine")
    }

    @Test
    fun onManualEngineSelectMarksSwitchingDuringProbing() = runTest {
        tunnelController.onProbing(EngineId.URNETWORK)
        advanceUntilIdle()

        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()

        val sw = tunnelController.switching.value
        assertEquals(EngineId.URNETWORK, sw?.from)
        assertEquals(EngineId.WARP, sw?.to)
    }

    @Test
    fun onManualEngineSelectNoSwitchingWhenIdle() = runTest {
        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()
        assertNull(
            tunnelController.switching.value,
            "Idle → switching marker не должен ставиться: нечего переключать",
        )
    }

    @Test
    fun onManualEngineSelectSameEngineDoesNotStartSwitching() = runTest {
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        advanceUntilIdle()

        viewModel.onManualEngineSelect(EngineId.WARP)
        advanceUntilIdle()

        assertNull(tunnelController.switching.value)
        assertEquals(listOf<EngineId?>(EngineId.WARP), settingsRepository.manualEngineUpdates)
    }
}
