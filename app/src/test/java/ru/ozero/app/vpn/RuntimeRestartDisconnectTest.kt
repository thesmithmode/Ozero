package ru.ozero.app.vpn

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.app.settings.SettingsRepositoryImpl
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.AutoStartGateway
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeRestartDisconnectTest {
    private val store = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())

        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            yield()
            data.value = next
            return next
        }
    }
    private val settings = SettingsRepositoryImpl(
        store,
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) = error("Unexpected boot receiver update")
        },
    )
    private val actions = mutableListOf<String?>()
    private lateinit var tunnel: TunnelController
    private lateinit var coordinator: RuntimeConfigRestartCoordinator

    private suspend fun TestScope.beginSwitch() {
        tunnel = TunnelController(watchdogScope = backgroundScope)
        connect(EngineId.WARP, 1080)
        settings.setManualEngine(EngineId.WARP)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startService(service: Intent): ComponentName? {
                assertEquals(OzeroVpnService::class.java.name, service.component?.className)
                actions += service.action
                tunnel.onDisconnecting()
                return null
            }
        }
        coordinator = RuntimeConfigRestartCoordinator(
            context,
            EngineRuntimeConfigRestartObserver(emptySet()),
            tunnel,
            settings,
        )
        coordinator.start(backgroundScope)
        runCurrent()
        settings.setEngineAutoPriority(listOf(EngineId.FPTN, EngineId.WARP))
        settings.setManualEngine(null)
        advanceTimeBy(EngineSettingsRestartObserver.RESTART_DEBOUNCE_MS_FOR_TESTS)
        runCurrent()
        assertEquals(listOf<String?>(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG), actions)
        assertEquals(EngineId.WARP, tunnel.switching.value?.from)
        assertNull(tunnel.switching.value?.to)
        tunnel.reset()
        tunnel.onProbing(EngineId.FPTN)
        tunnel.onConnecting(EngineId.FPTN)
        runCurrent()
        tunnel.onDisconnecting()
        runCurrent()
    }

    private fun connect(engine: EngineId, port: Int) {
        tunnel.onProbing(engine)
        tunnel.onConnecting(engine)
        tunnel.onEngineStarted(engine, port)
    }

    @Test
    fun queuedRequestWaitsThroughCandidateDisconnectAndRestartsOnlyTheConnectedFallback() = runTest {
        beginSwitch()
        assertTrue(coordinator.restartVpnIfRunning("profile changed during fallback"))
        advanceTimeBy(14_000)
        assertEquals(1, actions.size)
        tunnel.reset()
        connect(EngineId.WARP, 1081)
        runCurrent()
        assertEquals(List<String?>(2) { OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG }, actions)
        assertEquals(TunnelState.Disconnecting, tunnel.state.value)
        assertEquals(EngineId.WARP, tunnel.switching.value?.to)
        tunnel.reset()
        connect(EngineId.WARP, 1082)
        runCurrent()
        assertNull(tunnel.switching.value)
        assertEquals(TunnelState.Connected(EngineId.WARP, 1082), tunnel.state.value)
    }

    @Test
    fun stalledDisconnectDropsQueuedWorkAndPermitsFreshRestartAfterReconnect() = runTest {
        beginSwitch()
        assertTrue(coordinator.restartVpnIfRunning("superseded profile"))
        advanceTimeBy(15_001)
        assertNull(tunnel.switching.value)
        tunnel.reset()
        connect(EngineId.WARP, 1081)
        runCurrent()
        assertEquals(1, actions.size)
        settings.setManualEngine(EngineId.FPTN)
        advanceTimeBy(EngineSettingsRestartObserver.RESTART_DEBOUNCE_MS_FOR_TESTS)
        runCurrent()
        assertEquals(2, actions.size)
        assertEquals(EngineId.FPTN, tunnel.switching.value?.to)
        tunnel.reset()
        connect(EngineId.FPTN, 1082)
        runCurrent()
        assertNull(tunnel.switching.value)
        assertEquals(TunnelState.Connected(EngineId.FPTN, 1082), tunnel.state.value)
    }

    @Test
    fun failedAutoRestartDropsQueuedRequest() = runTest {
        beginSwitch()
        assertTrue(coordinator.restartVpnIfRunning("profile changed during fallback"))
        tunnel.reset()
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        runCurrent()
        tunnel.onEngineDied(EngineId.WARP, "fallback failed")
        runCurrent()

        assertNull(tunnel.switching.value)
        assertTrue(tunnel.state.value is TunnelState.Failed)
        assertEquals(1, actions.size)
    }
}
