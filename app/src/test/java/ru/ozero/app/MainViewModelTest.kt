package ru.ozero.app

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.components.PowerDiscState
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertIs

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModelTest : MainViewModelFixture() {
    @Test
    fun initialStateIsIdle() {
        assertIs<TunnelState.Idle>(viewModel.state.value)
    }

    @Test
    fun stateMirrorsTunnelControllerProbing() = runTest {
        tunnelController.onProbing()
        advanceUntilIdle()
        assertIs<TunnelState.Probing>(viewModel.state.value)
    }

    @Test
    fun stateMirrorsTunnelControllerConnected() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        assertIs<TunnelState.Connected>(viewModel.state.value)
    }

    @Test
    fun onVpnPermissionDeniedFromProbingMovesToFailed() = runTest {
        tunnelController.onProbing()
        advanceUntilIdle()
        viewModel.onVpnPermissionDenied()
        advanceUntilIdle()
        assertIs<TunnelState.Failed>(tunnelController.state.value)
    }

    @Test
    fun onVpnPermissionDeniedFromConnectingMovesToFailed() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        advanceUntilIdle()
        viewModel.onVpnPermissionDenied()
        advanceUntilIdle()
        assertIs<TunnelState.Failed>(tunnelController.state.value)
    }

    @Test
    fun onVpnPermissionDeniedFromConnectingKeepsCurrentEngine() = runTest {
        tunnelController.onProbing(EngineId.WARP)
        tunnelController.onConnecting(EngineId.WARP)
        advanceUntilIdle()

        viewModel.onVpnPermissionDenied()
        advanceUntilIdle()

        val failed = assertIs<TunnelState.Failed>(tunnelController.state.value)
        assertEquals(EngineId.WARP, failed.engineId)
    }

    @Test
    fun onVpnPermissionDeniedFromNamedProbingKeepsCurrentEngine() = runTest {
        tunnelController.onProbing(EngineId.URNETWORK)
        advanceUntilIdle()

        viewModel.onVpnPermissionDenied()
        advanceUntilIdle()

        val failed = assertIs<TunnelState.Failed>(tunnelController.state.value)
        assertEquals(EngineId.URNETWORK, failed.engineId)
    }

    @Test
    fun onVpnPermissionDeniedFromIdleIsNoOp() = runTest {
        viewModel.onVpnPermissionDenied()
        advanceUntilIdle()
        assertIs<TunnelState.Idle>(tunnelController.state.value)
    }

    @Test
    fun killswitchInitiallyFalse() {
        assertEquals(false, viewModel.killswitchActive.value)
    }

    @Test
    fun killswitchActiveMirrorsTunnelController() = runTest {
        tunnelController.onKillswitchEngaged(EngineId.BYEDPI, "test")
        advanceUntilIdle()
        assertEquals(true, viewModel.killswitchActive.value)
    }

    @Test
    fun killswitchClearsAfterRelease() = runTest {
        tunnelController.onKillswitchEngaged(EngineId.BYEDPI, "test")
        advanceUntilIdle()
        tunnelController.onKillswitchReleased()
        advanceUntilIdle()
        assertEquals(false, viewModel.killswitchActive.value)
    }

    @Test
    fun powerDiscStateReflectsSwitchingConnectedAndOff() = runTest {
        backgroundScope.launch { viewModel.powerDiscState.collect {} }
        tunnelController.onProbing()
        runCurrent()
        assertEquals(PowerDiscState.Connecting, viewModel.powerDiscState.value)

        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        runCurrent()
        assertEquals(PowerDiscState.Connected, viewModel.powerDiscState.value)

        tunnelController.onSwitchingStarted(EngineId.BYEDPI, EngineId.WARP)
        runCurrent()
        assertEquals(PowerDiscState.Switching, viewModel.powerDiscState.value)

        tunnelController.onDisconnecting()
        tunnelController.reset()
        runCurrent()
        assertEquals(PowerDiscState.Switching, viewModel.powerDiscState.value)

        tunnelController.onSwitchingFinished("test")
        runCurrent()
        assertEquals(PowerDiscState.Off, viewModel.powerDiscState.value)
    }

    @Test
    fun isReconnectingFalseInitially() = runTest {
        advanceUntilIdle()
        assertEquals(false, viewModel.isReconnecting.value)
    }

    @Test
    fun isReconnectingFalseOnFirstConnect() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        advanceUntilIdle()
        assertEquals(false, viewModel.isReconnecting.value)
    }

    @Test
    fun isReconnectingTrueAfterConnectedFailed() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        tunnelController.onEngineDied(EngineId.BYEDPI, "network loss")
        advanceUntilIdle()
        assertEquals(true, viewModel.isReconnecting.value)
    }

    @Test
    fun isReconnectingStaysTrueOnFailedThenProbingThenConnecting() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        tunnelController.onEngineDied(EngineId.BYEDPI, "lost")
        advanceUntilIdle()
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        advanceUntilIdle()
        assertEquals(true, viewModel.isReconnecting.value)
    }

    @Test
    fun isReconnectingClearsOnReconnectSuccess() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        tunnelController.onEngineDied(EngineId.BYEDPI, "lost")
        advanceUntilIdle()
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        assertEquals(false, viewModel.isReconnecting.value)
    }

    @Test
    fun isReconnectingFalseAfterUserDisconnect() = runTest {
        tunnelController.onProbing()
        tunnelController.onConnecting(EngineId.BYEDPI)
        tunnelController.onEngineStarted(EngineId.BYEDPI, 1080)
        advanceUntilIdle()
        tunnelController.onDisconnecting()
        tunnelController.reset()
        advanceUntilIdle()
        assertEquals(false, viewModel.isReconnecting.value)
    }

    @Test
    fun onConnectClickAndVpnPermissionGrantedAreNoOps() = runTest {
        viewModel.onConnectClick()
        viewModel.onVpnPermissionGranted()
        advanceUntilIdle()
        assertIs<TunnelState.Idle>(tunnelController.state.value)
    }
}
