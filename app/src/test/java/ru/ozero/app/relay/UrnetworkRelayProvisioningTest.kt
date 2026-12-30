package ru.ozero.app.relay

import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkProvideControlMode
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.setProvideNetworkMode
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class UrnetworkRelayProvisioningTest : UrnetworkRelayCoordinatorFixture() {
    @Test
    fun failedNetworkPreferenceReadDefaultsToWifiAndStillReleasesTheRelay() = runTest {
        setByClientJwt("test-jwt")
        configStore.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        var unavailable = false
        val store = object : ru.ozero.engineurnetwork.UrnetworkConfigStore by configStore {
            override fun config() = if (unavailable) {
                kotlinx.coroutines.flow.flow<UrnetworkConfig> { error("preferences unavailable") }
            } else {
                configStore.config()
            }
        }
        coordinator = UrnetworkRelayCoordinator(
            bridge = bridge,
            configStore = store,
            tunnelController = tunnelController,
            jwtBootstrapper = bootstrapper,
            pipeFactory = FakePipeFactory(),
            scope = backgroundScope,
        )
        coordinator.start()
        runCurrent()
        unavailable = true

        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, 0)
        runCurrent()
        assertEquals(UrnetworkProvideNetworkMode.WIFI, bridge.lastNetworkMode)
        tunnelStateFlow.value = TunnelState.Idle
        runCurrent()

        assertEquals(1, bridge.startCalls)
        assertEquals(1, bridge.stopCalls)
    }

    @Test
    fun `relay attach dummy IoLoop после успешного start`() = relayTest {
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

        assertEquals(1, bridge.startCalls)
        assertEquals(0, bridge.attachTunCalls, "relay dummy IoLoop не должен идти через consumer attachTun")
        assertEquals(1, bridge.attachRelayTunCalls, "dummy IoLoop должен быть создан после start")
    }

    @Test
    fun `relay не attach dummy IoLoop при failed start`() = relayTest {
        bridge.startResult = UrnetworkSdkBridge.StartResult.Failed("test")
        setByClientJwt("test-jwt")
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        advanceTimeBy(125_000L)
        runCurrent()

        assertEquals(0, bridge.attachRelayTunCalls)
    }

    @Test
    fun `relay forces always control mode and applies network mode`() = relayTest {
        setByClientJwt("test-jwt")
        configStore.update { it.copy(provideControlMode = UrnetworkProvideControlMode.AUTO) }
        configStore.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
        tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

        assertEquals(UrnetworkProvideControlMode.ALWAYS, bridge.lastControlMode)
        assertEquals(UrnetworkProvideNetworkMode.ALL, bridge.lastNetworkMode)
    }

    @Test
    fun `relay starts monitor and acquires lock with always-on provide`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            configStore.update { it.copy(provideEnabled = true) }
            configStore.setProvideNetworkMode(UrnetworkProvideNetworkMode.ALL)
            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

            verify { monitor.start(UrnetworkProvideNetworkMode.ALL) }
            verify { locks.acquire() }
        }
    }

    @Test
    fun `legacy opt out does not block monitor or relay lock`() {
        val monitor = mockk<RelayNetworkMonitor>(relaxed = true)
        val locks = mockk<RelayLockManager>(relaxed = true)
        relayTest(networkMonitor = monitor, relayLockManager = locks) {
            setByClientJwt("test-jwt")
            configStore.update { it.copy(provideEnabled = false) }
            tunnelStateFlow.value = TunnelState.Connected(EngineId.BYEDPI, socksPort = 1080)

            verify { monitor.start(UrnetworkProvideNetworkMode.WIFI) }
            verify { locks.acquire() }
            assertEquals(1, bridge.startCalls)
        }
    }

    @Test
    fun `relay closes dummy pipe when attach fails`() {
        val pipe = RecordingPipe()
        bridge.attachResult = UrnetworkSdkBridge.AttachResult.Failed("attach failed")
        relayTest(pipeFactory = FakePipeFactory(pipe)) {
            setByClientJwt("test-jwt")
            tunnelStateFlow.value = TunnelState.Connected(EngineId.WARP, socksPort = 0)

            assertEquals(1, bridge.attachRelayTunCalls)
            assertEquals(1, pipe.closeCalls)
        }
    }
}
