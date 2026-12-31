package ru.ozero.commonvpn

import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class BranchCoverageCompletionTest {

    private val states = listOf(
        TunnelState.Idle,
        TunnelState.Probing(EngineId.BYEDPI),
        TunnelState.Connecting(EngineId.BYEDPI),
        TunnelState.Connected(EngineId.BYEDPI, 1080),
        TunnelState.Disconnecting,
        TunnelState.Failed(EngineId.BYEDPI, "failure"),
    )
    private val allowed = setOf(
        TunnelState.Idle::class to TunnelState.Probing::class,
        TunnelState.Probing::class to TunnelState.Connecting::class,
        TunnelState.Probing::class to TunnelState.Failed::class,
        TunnelState.Probing::class to TunnelState.Disconnecting::class,
        TunnelState.Connecting::class to TunnelState.Connected::class,
        TunnelState.Connecting::class to TunnelState.Failed::class,
        TunnelState.Connecting::class to TunnelState.Disconnecting::class,
        TunnelState.Connected::class to TunnelState.Disconnecting::class,
        TunnelState.Connected::class to TunnelState.Failed::class,
        TunnelState.Disconnecting::class to TunnelState.Idle::class,
        TunnelState.Disconnecting::class to TunnelState.Failed::class,
        TunnelState.Failed::class to TunnelState.Probing::class,
        TunnelState.Failed::class to TunnelState.Idle::class,
        TunnelState.Failed::class to TunnelState.Disconnecting::class,
    )

    @Test
    fun `transition matrix accepts only documented state changes`() {
        for (from in states) {
            for (to in states) {
                assertEquals(from::class to to::class in allowed, isTunnelTransitionAllowed(from, to), "$from → $to")
            }
        }
    }

    @Test
    fun `public lifecycle signals publish the documented state or retain the existing session`() {
        for (from in states) {
            for (to in states) {
                val controller = controllerAt(from)
                val session = controller.connectedSession.value
                controller.signal(to)
                val expected = when {
                    // reset is unconditional; a late engine death while stopping is ignored.
                    to == TunnelState.Idle -> to
                    from == TunnelState.Disconnecting && to is TunnelState.Failed -> from
                    from::class to to::class in allowed -> to
                    else -> from
                }
                assertEquals(expected, controller.state.value, "$from → $to")
                if (from is TunnelState.Connected && expected == from) {
                    assertSame(session, controller.connectedSession.value, "$from → $to changed session")
                }
            }
        }
    }

    @Test
    fun `a killswitch failure while disconnecting is accepted even though a late engine death is ignored`() {
        val controller = controllerAt(TunnelState.Disconnecting)
        controller.onEngineDied(EngineId.BYEDPI, "late")
        assertEquals(TunnelState.Disconnecting, controller.state.value)
        controller.onKillswitchEngaged(EngineId.BYEDPI, "failure")
        assertEquals(TunnelState.Failed(EngineId.BYEDPI, "failure"), controller.state.value)
        assertTrue(controller.killswitchActive.value)
    }

    private fun controllerAt(from: TunnelState): TunnelController = TunnelController().apply {
        if (from != TunnelState.Idle) onProbing(EngineId.BYEDPI)
        if (from is TunnelState.Connecting || from is TunnelState.Connected) onConnecting(EngineId.BYEDPI)
        when (from) {
            is TunnelState.Connected -> onEngineStarted(from.engineId, from.socksPort)
            is TunnelState.Failed -> onEngineDied(from.engineId, from.reason)
            TunnelState.Disconnecting -> onDisconnecting()
            else -> Unit
        }
        assertEquals(from, state.value)
    }

    private fun TunnelController.signal(to: TunnelState) = when (to) {
        TunnelState.Idle -> reset()
        is TunnelState.Probing -> onProbing(to.engineId)
        is TunnelState.Connecting -> onConnecting(to.engineId)
        is TunnelState.Connected -> onEngineStarted(to.engineId, to.socksPort)
        is TunnelState.Failed -> onEngineDied(to.engineId, to.reason)
        TunnelState.Disconnecting -> onDisconnecting()
    }

    @Test
    fun `stats rebase detects either counter moving backwards`() {
        val baseline = TunnelStatsReadResult(100, 200, "tun0")

        assertFalse(TunnelStatsReadResult(100, 200, "tun0").shouldRebaseFrom(baseline, null))
        assertTrue(TunnelStatsReadResult(99, 200, "tun0").shouldRebaseFrom(baseline, baseline))
        assertTrue(TunnelStatsReadResult(100, 199, "tun0").shouldRebaseFrom(baseline, baseline))
        assertFalse(TunnelStatsReadResult(101, 201, "tun0").shouldRebaseFrom(baseline, baseline))
    }
}
