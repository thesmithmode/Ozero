package ru.ozero.app.vpn

import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import ru.ozero.enginescore.EngineRuntimeConfigProvider
import ru.ozero.enginescore.settings.AutoStartGateway
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeRestartForegroundRecoveryTest {
    private val settings = SettingsRepositoryImpl(
        object : DataStore<Preferences> {
            override val data = MutableStateFlow(emptyPreferences())
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences =
                transform(data.value).also { data.value = it }
        },
        object : AutoStartGateway {
            override fun setAutoStart(enabled: Boolean) = error("Unexpected boot receiver change")
        },
    )
    private val provider = object : EngineRuntimeConfigProvider {
        override val engineId = EngineId.WARP
        override val changes = MutableStateFlow<Any?>("initial")
        override val restartReason = "profile changed"
        override val includeStarting = false
        override val replayAfterStarting = true
    }
    private val tunnel = TunnelController()
    private lateinit var coordinator: RuntimeConfigRestartCoordinator
    private var background = false
    private var attempts = 0

    private fun connect(engine: EngineId) {
        tunnel.reset()
        tunnel.onProbing(engine)
        tunnel.onConnecting(engine)
        tunnel.onEngineStarted(engine, 1080)
    }

    private suspend fun TestScope.subscribe() {
        connect(EngineId.WARP)
        settings.setManualEngine(EngineId.WARP)
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun startService(service: Intent): ComponentName? {
                assertEquals(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG, service.action)
                attempts++
                if (background) throw IllegalStateException("background service start denied")
                tunnel.onDisconnecting()
                return null
            }
        }
        coordinator = RuntimeConfigRestartCoordinator(
            context,
            EngineRuntimeConfigRestartObserver(setOf(provider)),
            tunnel,
            settings,
        )
        coordinator.start(backgroundScope)
        runCurrent()
    }

    private fun TestScope.deliverSettings() {
        runCurrent()
        advanceTimeBy(EngineSettingsRestartObserver.RESTART_DEBOUNCE_MS_FOR_TESTS)
        runCurrent()
    }

    @Test
    fun runtimeObserverSurvivesBackgroundStartDenial() = runTest {
        subscribe()
        background = true
        provider.changes.value = "first"
        runCurrent()
        assertEquals(1, attempts)
        assertNull(tunnel.switching.value)
        background = false
        provider.changes.value = "second"
        runCurrent()
        assertEquals(2, attempts)
        assertEquals(TunnelState.Disconnecting, tunnel.state.value)
        connect(EngineId.WARP)
        runCurrent()
        assertNull(tunnel.switching.value)
        assertEquals(2, attempts)
    }

    @Test
    fun settingsObserverCanSwitchToAutoAfterBackgroundDenial() = runTest {
        subscribe()
        background = true
        settings.setManualEngine(EngineId.FPTN)
        deliverSettings()
        assertEquals(1, attempts)
        assertNull(tunnel.switching.value)
        background = false
        settings.setEngineAutoPriority(listOf(EngineId.FPTN, EngineId.WARP))
        settings.setManualEngine(null)
        deliverSettings()
        assertEquals(2, attempts)
        assertEquals(EngineId.WARP, tunnel.switching.value?.from)
        assertNull(tunnel.switching.value?.to)
        connect(EngineId.WARP)
        runCurrent()
        assertNull(tunnel.switching.value)
    }

    @Test
    fun failedStartupDropsQueuedRestartAndNewProfileAppliesAfterReconnect() = runTest {
        subscribe()
        provider.changes.value = "first"
        runCurrent()
        assertTrue(coordinator.restartVpnIfRunning("queued"))
        tunnel.reset()
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        runCurrent()
        tunnel.onEngineDied(EngineId.WARP, "startup failed")
        runCurrent()
        assertIs<TunnelState.Failed>(tunnel.state.value)
        assertNull(tunnel.switching.value)
        connect(EngineId.WARP)
        runCurrent()
        assertEquals(1, attempts)
        provider.changes.value = "new"
        runCurrent()
        assertEquals(2, attempts)
        connect(EngineId.WARP)
        runCurrent()
        assertNull(tunnel.switching.value)
    }

    @Test
    fun cancellationDuringStartupReleasesQueueForNextForegroundEdit() = runTest {
        subscribe()
        val restart = launch { coordinator.restartVpnIfRunning("first") }
        runCurrent()
        assertTrue(coordinator.restartVpnIfRunning("queued"))
        tunnel.reset()
        tunnel.onProbing(EngineId.WARP)
        tunnel.onConnecting(EngineId.WARP)
        runCurrent()
        restart.cancelAndJoin()
        assertNull(tunnel.switching.value)
        tunnel.onDisconnecting()
        connect(EngineId.WARP)
        runCurrent()
        assertEquals(1, attempts)
        settings.setManualEngine(EngineId.FPTN)
        deliverSettings()
        assertEquals(2, attempts)
        connect(EngineId.FPTN)
        runCurrent()
        assertNull(tunnel.switching.value)
    }
}
