package ru.ozero.app.relay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRelayRetryTimelineTest : UrnetworkRelayCoordinatorFixture() {
    @Test
    fun `exhausted retries respect each backoff and a later tunnel session can recover`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("unavailable")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        assertEquals(1, bridge.startCalls)

        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(1, bridge.startCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, bridge.startCalls)
        advanceTimeBy(29_999L)
        runCurrent()
        assertEquals(2, bridge.startCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(3, bridge.startCalls)
        advanceTimeBy(89_999L)
        runCurrent()
        assertEquals(3, bridge.startCalls)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(4, bridge.startCalls)
        assertEquals(0, bridge.attachRelayTunCalls)

        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(4, bridge.startCalls)
        tunnelStateFlow.value = TunnelState.Idle
        bridge.startResult = UrnetworkSdkBridge.StartResult.Success
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, 1080)
        runCurrent()
        assertEquals(5, bridge.startCalls)
        assertEquals(1, bridge.attachRelayTunCalls)
        assertEquals(false, bridge.lastProvidePaused)
        tunnelStateFlow.value = TunnelState.Idle
        runCurrent()
        assertEquals(1, bridge.stopCalls)
    }
}
