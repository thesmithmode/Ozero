package ru.ozero.app.ui

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
import ru.ozero.app.ui.settings.engines.FakeUrnetworkBridge
import ru.ozero.commonnet.IpInfo
import ru.ozero.commonnet.IpInfoProvider
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelController
import ru.ozero.enginescore.EngineId
import ru.ozero.commonvpn.TunnelState
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectionPermissionRecoveryTest {
    private val tunnel = TunnelController()
    private lateinit var model: MainViewModel
    private var directRequests = 0

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(StandardTestDispatcher())
        val provider = object : IpInfoProvider {
            override suspend fun fetch(): Result<IpInfo> {
                directRequests++
                return Result.failure(IllegalStateException("unexpected direct request"))
            }
        }
        model = MainViewModel(tunnel, HealthMonitor(), FakeSettingsRepo(), FakeUrnetworkBridge(), provider, emptySet())
    }

    @AfterEach
    fun tearDown() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    @Test
    fun denialDuringConnectionFailsThenAnotherEngineCanRecover() = runTest {
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        runCurrent()
        model.onVpnPermissionDenied()
        runCurrent()
        val failure = assertIs<TunnelState.Failed>(model.state.value)
        assertEquals(EngineId.WARP, failure.engineId)
        assertEquals("VPN permission denied", failure.reason)
        assertNull(tunnel.activeSocksRoute())

        tunnel.onProbing(EngineId.FPTN)
        tunnel.onConnecting(EngineId.FPTN)
        tunnel.onEngineStarted(EngineId.FPTN, 2080)
        runCurrent()
        assertEquals(TunnelState.Connected(EngineId.FPTN, 2080), model.state.value)
        assertEquals(2080, tunnel.activeSocksRoute()?.port)
        assertFalse(model.isReconnecting.value)
        assertEquals(0, directRequests)
    }

    @Test
    fun lateDenialAndOldEngineFailureDoNotDestroyReplacementRoute() = runTest {
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        tunnel.onEngineStarted(EngineId.WARP, 1080)
        val oldRoute = requireNotNull(tunnel.activeSocksRoute())
        var cancellations = 0
        assertTrue(oldRoute.register { cancellations++ })

        model.onManualEngineSelect(EngineId.FPTN)
        runCurrent()
        assertEquals(1, cancellations)
        assertNull(tunnel.activeSocksRoute())
        assertFalse(oldRoute.register { cancellations++ })

        tunnel.onEngineDied(EngineId.WARP, "stopped")
        tunnel.onProbing(EngineId.FPTN)
        tunnel.onConnecting(EngineId.FPTN)
        tunnel.onEngineStarted(EngineId.FPTN, 2080)
        runCurrent()
        val replacement = requireNotNull(tunnel.activeSocksRoute())
        model.onVpnPermissionDenied()
        tunnel.onEngineDied(EngineId.WARP, "late failure")
        runCurrent()
        assertEquals(TunnelState.Connected(EngineId.FPTN, 2080), model.state.value)
        assertTrue(replacement === tunnel.activeSocksRoute())
        assertEquals(1, cancellations)
        assertEquals(0, directRequests)
    }

    @Test
    fun killswitchCancelsInFlightRouteAndDenialCannotReleaseIt() = runTest {
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        tunnel.onEngineStarted(EngineId.WARP, 1080)
        val route = requireNotNull(tunnel.activeSocksRoute())
        var cancellations = 0
        assertTrue(route.register { cancellations++ })
        tunnel.onKillswitchEngaged(EngineId.WARP, "network lost")
        runCurrent()
        model.onVpnPermissionDenied()
        runCurrent()
        assertEquals(1, cancellations)
        assertTrue(model.killswitchActive.value)
        assertEquals("network lost", assertIs<TunnelState.Failed>(model.state.value).reason)
        assertNull(tunnel.activeSocksRoute())
        assertFalse(route.register { cancellations++ })
        assertEquals(0, directRequests)
    }
}
