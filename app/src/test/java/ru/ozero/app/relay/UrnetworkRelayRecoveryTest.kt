package ru.ozero.app.relay

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.engineurnetwork.UrnetworkProvideControlMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRelayRecoveryTest : UrnetworkRelayCoordinatorFixture() {
    @Test
    fun `watchdog stops unhealthy owned relay and releases resources`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            bridge.diagnosticsResult = "device=null"
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

            advanceTimeBy(60_000L)
            runCurrent()

            assertEquals(1, bridge.stopCalls)
            verify { monitor.stop() }
            verify { locks.release() }
        }
    }

    @Test
    fun `start exception retries after five seconds and later success cancels remaining retries`() = relayTest {
        bridge.failStart = true
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        advanceTimeBy(4_999L)
        runCurrent()
        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.attachRelayTunCalls)

        bridge.failStart = false
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(2, bridge.startCalls)
        assertEquals(1, bridge.attachRelayTunCalls)
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(2, bridge.startCalls)
        assertEquals(0, bridge.stopCalls)
    }

    @Test
    fun `stop during backoff cancels delayed retries and future tunnel events`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("temporarily unavailable")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        advanceTimeBy(5_000L)
        runCurrent()
        assertEquals(2, bridge.startCalls)

        coordinator.stop()
        bridge.startResult = UrnetworkSdkBridge.StartResult.Success
        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, 1080)
        advanceTimeBy(125_000L)
        runCurrent()

        assertEquals(2, bridge.startCalls)
        assertEquals(0, bridge.attachRelayTunCalls)
        assertEquals(0, bridge.setProvidePausedCalls)
    }

    @Test
    fun `throwing attachment and pipe close leave no handle for disconnect or explicit stop`() {
        var closeCalls = 0
        val pipe = AutoCloseable {
            closeCalls++
            error("close failed")
        }
        bridge.failAttach = true
        relayTest(pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
            assertEquals(1, closeCalls)
            assertEquals(false, bridge.lastProvidePaused)
            assertEquals(UrnetworkProvideControlMode.ALWAYS, bridge.lastControlMode)

            tunnelStateFlow.value = TunnelState.Disconnecting
            tunnelStateFlow.value = TunnelState.Idle
            coordinator.stop()
            assertEquals(1, bridge.stopCalls)
            assertEquals(1, closeCalls)
        }
    }

    @Test
    fun `failed provider controls still leave the watchdog responsible for dummy pipe cleanup`() {
        val pipe = RecordingPipe()
        relayTest(pipeFactory = FakePipeFactory(pipe)) {
            bridge.failControls = true
            bridge.failDiagnostics = true
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)

            assertEquals(false, bridge.lastProvidePaused)
            assertEquals(UrnetworkProvideControlMode.ALWAYS, bridge.lastControlMode)
            assertEquals(UrnetworkProvideNetworkMode.WIFI, bridge.lastNetworkMode)
            assertEquals(0, pipe.closeCalls)
            advanceTimeBy(60_000L)
            runCurrent()

            assertEquals(1, bridge.stopCalls)
            assertEquals(1, pipe.closeCalls)
        }
    }

    @Test
    fun `watchdog diagnostics exception releases each resource despite independent cleanup failures`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        every { monitor.stop() } throws IllegalStateException("monitor unavailable")
        every { locks.release() } throws IllegalStateException("lock unavailable")
        val pipe = RecordingPipe()
        relayTest(networkMonitor = monitor, relayLockManager = locks, pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
            bridge.failDiagnostics = true
            bridge.failStop = true
            advanceTimeBy(59_999L)
            runCurrent()
            assertEquals(0, pipe.closeCalls)
            advanceTimeBy(1L)
            runCurrent()
            assertEquals(1, pipe.closeCalls)
            tunnelStateFlow.value = TunnelState.Idle
            advanceTimeBy(120_000L)
            runCurrent()

            verify(exactly = 1) { monitor.stop() }
            verify(exactly = 1) { locks.release() }
            assertEquals(1, bridge.stopCalls)
            assertEquals(1, pipe.closeCalls)
        }
    }

    @Test
    fun `monitor and lock acquisition failures do not prevent shutdown or next connection`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        every { monitor.start(any()) } throws IllegalStateException("registration failed")
        every { locks.acquire() } throws IllegalStateException("lock unavailable")
        val pipe = RecordingPipe()
        relayTest(networkMonitor = monitor, relayLockManager = locks, pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
            tunnelStateFlow.value = TunnelState.Idle
            assertEquals(1, bridge.stopCalls)
            assertEquals(1, pipe.closeCalls)
            verify(exactly = 1) { monitor.stop() }
            verify(exactly = 1) { locks.release() }

            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, 1080)
            verify(exactly = 2) { monitor.start(any()) }
            verify(exactly = 2) { locks.acquire() }
            assertEquals(2, bridge.startCalls)
            assertEquals(2, bridge.attachRelayTunCalls)
        }
    }
}
