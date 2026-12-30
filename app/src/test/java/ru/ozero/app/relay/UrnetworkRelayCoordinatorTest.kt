package ru.ozero.app.relay

import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRelayCoordinatorTest : UrnetworkRelayCoordinatorFixture() {
    @Test
    fun `relay запускается для ByeDPI когда JWT есть`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `relay запускается для WARP когда JWT есть`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

        assertEquals(1, bridge.startCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `relay не запускает bridge и не трогает setProvidePaused для URnetwork движка`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)

        assertEquals(0, bridge.startCalls)
        assertEquals(0, bridge.setProvidePausedCalls)
    }

    @Test
    fun `relay передаёт setProvidePaused false когда provideEnabled true в configStore`() = relayTest {
        setByClientJwt("test-jwt")
        configStore.update { it.copy(provideEnabled = true) }
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `legacy opt out не отключает обязательный relay`() = relayTest {
        setByClientJwt("test-jwt")
        configStore.update { it.copy(provideEnabled = false) }
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(1, bridge.setProvidePausedCalls)
        assertEquals(false, bridge.lastProvidePaused)
    }

    @Test
    fun `relay останавливает bridge при Idle если был owned`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        assertEquals(1, bridge.startCalls)

        bridge.running = true
        tunnelStateFlow.value = TunnelState.Idle

        assertEquals(1, bridge.stopCalls)
    }

    @Test
    fun `relay не останавливает bridge при Idle если не был owned`() = relayTest {
        tunnelStateFlow.value = TunnelState.Idle

        assertEquals(0, bridge.stopCalls)
    }

    @Test
    fun `relay ownership сбрасывается когда URnetwork становится активным`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
        assertEquals(1, bridge.startCalls)

        bridge.running = true
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)

        assertEquals(0, bridge.stopCalls, "URnetwork engine owns bridge — coordinator не должен останавливать")
    }

    @Test
    fun `relay не вызывает consumer connect после успешного start`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(0, bridge.connectBestAvailableCalls)
    }

    @Test
    fun `connectBestAvailable не вызывается при failed start`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("test")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        advanceTimeBy(125_000L)
        runCurrent()

        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(4, bridge.startCalls, "retry after each configured backoff")
    }

    @Test
    fun `relay перезапускается при смене с URnetwork на ByeDPI`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, socksPort = 0)
        assertEquals(0, bridge.startCalls)

        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(1, bridge.attachRelayTunCalls)
    }

    @Test
    fun `relay при смене WARP на ByeDPI перезапускается без consumer connect`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)
        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(1, bridge.attachRelayTunCalls)

        bridge.running = true
        tunnelStateFlow.value = TunnelState.Idle
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(2, bridge.startCalls)
        assertEquals(0, bridge.connectBestAvailableCalls)
        assertEquals(2, bridge.attachRelayTunCalls)
    }

    @Test
    fun `legacy opt out cannot stop owned relay`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)
            assertEquals(1, bridge.startCalls)

            configStore.update { it.copy(provideEnabled = false) }

            assertEquals(0, bridge.stopCalls)
            verify(exactly = 0) { monitor.stop() }
            verify(exactly = 0) { locks.release() }
        }
    }

    @Test
    fun `restarting observation keeps one subscription and relinquishes watchdog on engine takeover`() = relayTest {
        coordinator.start()
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        assertEquals(1, bridge.startCalls)

        tunnelStateFlow.value = TunnelState.Connected(EngineId.URNETWORK, 0)
        bridge.diagnosticsResult = "device=null"
        advanceTimeBy(60_000L)
        runCurrent()

        assertEquals(0, bridge.stopCalls)
    }
}
