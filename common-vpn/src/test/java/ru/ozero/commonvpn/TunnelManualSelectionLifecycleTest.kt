package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TunnelManualSelectionLifecycleTest {
    @Test
    fun idleAndAutomaticProbeDoNotInventARunningEngineAndConnectingOwnsCommittedChoices() {
        val controller = TunnelController()
        val owner = Any()
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertEquals(TunnelState.Idle, controller.state.value)
        assertNull(controller.switching.value)

        controller.onProbing()
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertEquals(TunnelState.Probing(), controller.state.value)
        assertNull(controller.switching.value)

        controller.onConnecting(EngineId.WARP)
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertEquals(TunnelState.Connecting(EngineId.WARP), controller.state.value)
        assertNull(controller.switching.value)
        controller.onManualSelectionCommitted(owner, EngineId.FPTN)
        assertEquals(SwitchingTransition(EngineId.WARP, EngineId.FPTN), controller.switching.value)
        controller.onManualSelectionCommitted(owner, null)
        assertEquals(SwitchingTransition(EngineId.WARP, null), controller.switching.value)
        controller.onManualSelectionCommitted(owner, EngineId.WARP)
        assertNull(controller.switching.value)
        controller.onEngineStarted(EngineId.WARP, 1080)
        assertEquals(TunnelState.Connected(EngineId.WARP, 1080), controller.state.value)
    }

    @Test
    fun newPreferenceWhileStoppingDiscardsOnlyTheUsersUnclaimedProbeHint() {
        val controller = TunnelController()
        val owner = Any()
        controller.onProbing(EngineId.WARP)
        controller.onManualSelectionCommitted(owner, EngineId.FPTN)
        assertEquals(TunnelState.Probing(EngineId.WARP), controller.state.value)
        val requested = SwitchingTransition(EngineId.WARP, EngineId.FPTN)
        assertEquals(requested, controller.switching.value)

        controller.onDisconnecting()
        assertEquals(TunnelState.Disconnecting, controller.state.value)
        assertEquals(requested, controller.switching.value)
        controller.onManualSelectionCommitted(owner, EngineId.OPERA)
        assertNull(controller.switching.value)
        assertEquals(TunnelState.Disconnecting, controller.state.value)

        controller.onSwitchingStarted(EngineId.WARP, EngineId.FPTN)
        controller.onManualSelectionCommitted(owner, EngineId.OPERA)
        assertEquals(requested, controller.switching.value)
        controller.onSwitchingFinished("coordinator completed stop")
        assertNull(controller.switching.value)
    }
}
