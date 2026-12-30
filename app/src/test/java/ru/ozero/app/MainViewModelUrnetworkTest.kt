package ru.ozero.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelUrnetworkTest : MainViewModelFixture() {
    @Test
    fun urnetworkPeerSearchSecondsZeroWhenIdle() = runTest {
        backgroundScope.launch { viewModel.urnetworkPeerSearchSeconds.collect {} }
        runCurrent()
        advanceTimeBy(2_500)
        runCurrent()
        assertEquals(0, viewModel.urnetworkPeerSearchSeconds.value)
    }

    @Test
    fun urnetworkPeerSearchSecondsZeroWhenDifferentEngineConnected() = runTest {
        backgroundScope.launch { viewModel.urnetworkPeerSearchSeconds.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        runCurrent()
        advanceTimeBy(3_500)
        runCurrent()
        assertEquals(0, viewModel.urnetworkPeerSearchSeconds.value)
    }

    @Test
    fun urnetworkPeerSearchSecondsZeroDuringGracePeriod() = runTest {
        val bridge = FakeUrnetworkBridge(peers = 0)
        val vm = newViewModel(bridge = bridge)
        backgroundScope.launch { vm.urnetworkPeerSearchSeconds.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 1080)
        runCurrent()
        advanceTimeBy(9_500)
        runCurrent()
        assertEquals(0, vm.urnetworkPeerSearchSeconds.value)
    }

    @Test
    fun urnetworkPeerSearchSecondsIncrementsAfterGracePeriod() = runTest {
        val bridge = FakeUrnetworkBridge(peers = 0)
        val vm = newViewModel(bridge = bridge)
        backgroundScope.launch { vm.urnetworkPeerSearchSeconds.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 1080)
        runCurrent()
        advanceTimeBy(14_500)
        runCurrent()
        assertEquals(5, vm.urnetworkPeerSearchSeconds.value)
    }

    @Test
    fun urnetworkPeerSearchSecondsResetsWhenPeersAppear() = runTest {
        val bridge = FakeUrnetworkBridge(peers = 0)
        val vm = newViewModel(bridge = bridge)
        backgroundScope.launch { vm.urnetworkPeerSearchSeconds.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 1080)
        runCurrent()
        advanceTimeBy(3_500)
        runCurrent()
        bridge.peers = 5
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(0, vm.urnetworkPeerSearchSeconds.value)
    }

    @Test
    fun urnetworkPeerCountReflectsRunningBridge() = runTest {
        val bridge = FakeUrnetworkBridge(peers = 7)
        val vm = newViewModel(bridge = bridge)
        backgroundScope.launch { vm.urnetworkPeerCount.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 1080)
        runCurrent()
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(7, vm.urnetworkPeerCount.value)
    }

    @Test
    fun urnetworkPeerCountZeroWhenBridgeNotRunning() = runTest {
        val bridge = FakeUrnetworkBridge(peers = 7, running = false)
        val vm = newViewModel(bridge = bridge)
        backgroundScope.launch { vm.urnetworkPeerCount.collect {} }
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.URNETWORK)
        tunnelController.onEngineStarted(EngineId.URNETWORK, 1080)
        runCurrent()
        advanceTimeBy(2_100)
        runCurrent()
        assertEquals(0, vm.urnetworkPeerCount.value)
    }
}
