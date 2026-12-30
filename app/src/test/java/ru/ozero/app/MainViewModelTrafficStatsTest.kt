package ru.ozero.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.IpProbeRoute
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTrafficStatsTest : MainViewModelFixture() {
    @Test
    fun statsInitiallyNull() {
        assertNull(viewModel.stats.value)
    }

    @Test
    fun stagnantInitiallyFalse() {
        assertEquals(false, viewModel.stagnant.value)
    }

    @Test
    fun speedHistoryClearedDuringSwitching() = runTest {
        val sample = TunnelStats(txPackets = 1, txBytes = 100, rxPackets = 2, rxBytes = 200, timestampMs = 1)
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        tunnelController.updateStats(sample)
        advanceUntilIdle()
        assertTrue(viewModel.speedHistory.value.isNotEmpty())

        tunnelController.onSwitchingStarted(EngineId.BYEDPI, EngineId.WARP)
        advanceUntilIdle()

        assertEquals(emptyList(), viewModel.speedHistory.value)
    }

    @Test
    fun speedHistoryRestoredAfterViewModelRecreatedDuringConnectedSession() = runTest {
        val sample = TunnelStats(txPackets = 1, txBytes = 100, rxPackets = 2, rxBytes = 200, timestampMs = 1)
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        tunnelController.updateStats(sample)
        advanceUntilIdle()
        val historyBeforeRecreate = viewModel.speedHistory.value
        assertTrue(historyBeforeRecreate.isNotEmpty())

        val recreated = newViewModel()
        advanceUntilIdle()

        assertTrue(
            recreated.speedHistory.value.containsAll(historyBeforeRecreate),
            "speedHistory должна восстанавливаться при пересоздании MainViewModel во время активной сессии",
        )
    }

    @Test
    fun speedHistoryKeepsSamplesAfterNormalJitter() = runTest {
        val first = TunnelStats(txPackets = 1, txBytes = 100, rxPackets = 2, rxBytes = 200, timestampMs = 1)
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        tunnelController.updateStats(first)
        advanceUntilIdle()
        val beforeGap = viewModel.speedHistory.value.last()

        Thread.sleep(1_100)
        val second = TunnelStats(txPackets = 2, txBytes = 150, rxPackets = 3, rxBytes = 260, timestampMs = 2)
        tunnelController.updateStats(second)
        advanceUntilIdle()

        val historyAfterGap = viewModel.speedHistory.value
        assertEquals(2, historyAfterGap.size)
        assertEquals(beforeGap, historyAfterGap.first())
        assertTrue(historyAfterGap.last().tsMs > beforeGap.tsMs)
    }

    @Test
    fun speedHistoryGapAfterBackgroundKeepsPreviousSeries() = runTest {
        val first = TunnelStats(txPackets = 1, txBytes = 100, rxPackets = 2, rxBytes = 200, timestampMs = 1)
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        tunnelController.updateStats(first)
        advanceUntilIdle()
        val beforeGap = viewModel.speedHistory.value.last()

        Thread.sleep(5_100)
        val second = TunnelStats(txPackets = 2, txBytes = 150, rxPackets = 3, rxBytes = 260, timestampMs = 2)
        tunnelController.updateStats(second)
        advanceUntilIdle()

        val historyAfterGap = viewModel.speedHistory.value
        assertEquals(2, historyAfterGap.size)
        assertEquals(beforeGap, historyAfterGap.first())
        assertTrue(historyAfterGap.last().tsMs > beforeGap.tsMs)
    }

    @Test
    fun speedHistoryClearedWhenNotSwitching() = runTest {
        val sample = TunnelStats(txPackets = 1, txBytes = 100, rxPackets = 2, rxBytes = 200, timestampMs = 1)
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        tunnelController.updateStats(sample)
        advanceUntilIdle()
        assertTrue(viewModel.speedHistory.value.isNotEmpty())

        tunnelController.onDisconnecting()
        tunnelController.reset()
        advanceUntilIdle()

        assertEquals(emptyList(), viewModel.speedHistory.value)
    }

    @Test
    fun statsMirrorsTunnelController() = runTest {
        val snapshot = TunnelStats(
            txPackets = 5,
            txBytes = 256,
            rxPackets = 10,
            rxBytes = 1024,
            timestampMs = 42,
        )
        tunnelController.updateStats(snapshot)
        advanceUntilIdle()
        assertEquals(snapshot, viewModel.stats.value)
    }

    @Test
    fun healthStatusInitiallyUnknown() {
        assertEquals(HealthMonitor.Status.UNKNOWN, viewModel.healthStatus.value)
    }

    @Test
    fun currentEngineDegradedTrueForTrackedEngineWithZeroActiveConnections() = runTest {
        val stats = MutableStateFlow(EngineStats(activeConnections = 0))
        val warp = FakeEnginePlugin(
            EngineId.WARP,
            route = { IpProbeRoute.Default },
            statsFlow = stats.asStateFlow(),
        )
        val vm = newViewModel(plugins = setOf(byedpiPlugin, warp, urnetworkPlugin))
        backgroundScope.launch { vm.currentEngineDegraded.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        runCurrent()
        assertEquals(true, vm.currentEngineDegraded.value)
    }

    @Test
    fun currentEngineDegradedFalseWhenTrackedEngineHasActiveConnections() = runTest {
        val stats = MutableStateFlow(EngineStats(activeConnections = 2))
        val warp = FakeEnginePlugin(
            EngineId.WARP,
            route = { IpProbeRoute.Default },
            statsFlow = stats.asStateFlow(),
        )
        val vm = newViewModel(plugins = setOf(byedpiPlugin, warp, urnetworkPlugin))
        backgroundScope.launch { vm.currentEngineDegraded.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.WARP)
        tunnelController.onEngineStarted(EngineId.WARP, 0)
        runCurrent()
        assertEquals(false, vm.currentEngineDegraded.value)
    }
}
