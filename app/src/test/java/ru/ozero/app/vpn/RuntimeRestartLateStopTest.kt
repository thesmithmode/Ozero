package ru.ozero.app.vpn

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsRepository
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeRestartLateStopTest {
    @Test
    fun lateStopAfterTimeoutDoesNotReviveQueuedRestartAndFreshRequestSucceeds() = runTest {
        val tunnel = TunnelController()
        fun connect() {
            tunnel.reset()
            tunnel.onProbing(EngineId.WARP)
            tunnel.onConnecting(EngineId.WARP)
            tunnel.onEngineStarted(EngineId.WARP, 1080)
        }
        connect()
        val actions = mutableListOf<String>()
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startService(service: Intent): ComponentName? {
                actions += requireNotNull(service.action)
                if (actions.size > 1) {
                    tunnel.onDisconnecting()
                    launch { connect() }
                }
                return null
            }
        }
        val coordinator = RuntimeConfigRestartCoordinator(
            context, EngineRuntimeConfigRestartObserver(emptySet()), tunnel, mockk<SettingsRepository>(),
        )
        val first = async { coordinator.restartVpnIfRunning("first") }
        runCurrent()
        assertTrue(coordinator.restartVpnIfRunning("queued configuration"))
        advanceTimeBy(11_001)
        runCurrent()
        assertFalse(first.await())
        assertNull(tunnel.switching.value)
        tunnel.onDisconnecting()
        runCurrent()
        connect()
        runCurrent()
        assertEquals(listOf(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG), actions)
        val retry = async { coordinator.restartVpnIfRunning("fresh configuration") }
        runCurrent()
        assertTrue(retry.await())
        assertEquals(List(2) { OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG }, actions)
        assertEquals(TunnelState.Connected(EngineId.WARP, 1080), tunnel.state.value)
        assertNull(tunnel.switching.value)
    }
}
