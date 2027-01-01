package ru.ozero.app.vpn

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.commonvpn.OzeroVpnService
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EngineRuntimeConfigProvider
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RuntimeConfigRestartMatrixTest {

    @Test
    fun idleBaselineDoesNotRestart() = checkRestart(configChanged = false)

    @Test
    fun connectedBaselineDoesNotRestart() = checkRestart(configChanged = false, activeEngine = EngineId.WARP)

    @Test
    fun idleChangeDoesNotRestart() = checkRestart(configChanged = true)

    @Test
    fun idleChangeBecomesBaselineOnConnect() = checkRestart(configChanged = true, activateAfterChange = true)

    @Test
    fun matchingChangeRestartsConnectedEngine() = checkRestart(configChanged = true, activeEngine = EngineId.WARP)

    @Test
    fun unrelatedChangeDoesNotRestartConnectedEngine() =
        checkRestart(configChanged = true, activeEngine = EngineId.FPTN)

    private fun checkRestart(
        configChanged: Boolean,
        activeEngine: EngineId? = null,
        activateAfterChange: Boolean = false,
    ) = runTest {
        val actions = mutableListOf<String?>()
        val serviceComponents = mutableListOf<String?>()
        val changes = MutableStateFlow<Any?>("baseline")
        val controller = TunnelController()
        if (activeEngine != null) controller.setState(TunnelState.Connected(activeEngine, 51820))
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions, serviceComponents) {
                controller.setState(TunnelState.Disconnecting)
                launch { controller.setState(TunnelState.Connected(EngineId.WARP, 51820)) }
            },
            observer = EngineRuntimeConfigRestartObserver(setOf(runtimeProvider(EngineId.WARP, changes))),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )

        coordinator.start(backgroundScope)
        runCurrent()
        if (configChanged) changes.value = "changed"
        runCurrent()
        if (activateAfterChange) {
            controller.setState(TunnelState.Connected(EngineId.WARP, 51820))
            runCurrent()
        }

        val shouldRestart = configChanged && activeEngine == EngineId.WARP
        val expectedActions: List<String?> = if (shouldRestart) {
            listOf(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG)
        } else {
            emptyList<String?>()
        }
        assertEquals(expectedActions, actions)
        val expectedComponents = if (shouldRestart) {
            listOf(OzeroVpnService::class.java.name)
        } else {
            emptyList()
        }
        assertEquals(expectedComponents, serviceComponents)
        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
    }

    @Test
    fun `queued restart waits until the previous connection settles`() = verifyQueuedRestart(failed = false)

    @Test
    fun `failure during settle drops queued restart but permits a later retry`() = verifyQueuedRestart(failed = true)

    private fun verifyQueuedRestart(failed: Boolean) = runTest {
        val actions = mutableListOf<String?>()
        val controller = TunnelController()
        controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
        val allowFirstStart = CompletableDeferred<Unit>()
        val settling = CompletableDeferred<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            var sawSwitching = false
            controller.switching.collect { switching ->
                if (switching != null) {
                    sawSwitching = true
                } else if (sawSwitching && !settling.isCompleted) {
                    controller.setState(TunnelState.Connecting(EngineId.FPTN))
                    settling.complete(Unit)
                }
            }
        }
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions) {
                controller.setState(TunnelState.Disconnecting)
                launch {
                    if (actions.size == 1) allowFirstStart.await()
                    controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
                }
            },
            observer = EngineRuntimeConfigRestartObserver(emptySet()),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )
        val first = launch { assertEquals(!failed, coordinator.restartVpnIfRunning("first")) }
        runCurrent()
        assertTrue(coordinator.restartVpnIfRunning("queued"))
        allowFirstStart.complete(Unit)
        runCurrent()

        assertTrue(settling.isCompleted)
        assertTrue(first.isActive)
        assertEquals(1, actions.size)
        assertEquals(1, coordinator.restartQueue().size)
        val connected = TunnelState.Connected(EngineId.FPTN, 51820)
        controller.setState(if (failed) TunnelState.Failed(EngineId.FPTN, "settle failed") else connected)
        runCurrent()
        assertTrue(first.isCompleted)
        first.join()
        if (failed) {
            assertEquals(1, actions.size)
            assertTrue(coordinator.restartQueue().isEmpty())
            assertFalse(coordinator.restartInProgress())
            assertNull(controller.switching.value)
            controller.setState(connected)
            assertTrue(coordinator.restartVpnIfRunning("retry"))
        }

        assertEquals(List<String?>(2) { OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG }, actions)
        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
        assertNull(controller.switching.value)
    }

    @Test
    fun `cancellation clears queued restarts and switching state`() = runTest {
        val actions = mutableListOf<String?>()
        val controller = TunnelController()
        controller.setState(TunnelState.Connected(EngineId.WARP, 51820))
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions) { controller.setState(TunnelState.Disconnecting) },
            observer = EngineRuntimeConfigRestartObserver(emptySet()),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )
        val first = launch { coordinator.restartVpnIfRunning("first-request") }
        runCurrent()
        assertTrue(coordinator.restartInProgress())
        assertTrue(coordinator.restartVpnIfRunning("queued-request"))

        first.cancel()
        first.join()

        assertEquals(listOf<String?>(OzeroVpnService.ACTION_RESTART_RUNTIME_CONFIG), actions)
        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
        assertNull(controller.switching.value)
    }

    @Test
    fun `cancelling an FPTN restart during queued settle releases the runner for future requests`() =
        verifySettleCancellation(newManualSwitch = false)

    @Test
    fun `cancelling a settled restart leaves a new manual switching transition intact`() =
        verifySettleCancellation(newManualSwitch = true)

    private fun verifySettleCancellation(newManualSwitch: Boolean) = runTest {
        val actions = mutableListOf<String?>()
        val controller = TunnelController()
        controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
        val allowFirstStart = CompletableDeferred<Unit>()
        val transitioned = CompletableDeferred<Unit>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            var sawSwitching = false
            controller.switching.collect { switching ->
                if (switching != null) {
                    sawSwitching = true
                } else if (sawSwitching && !transitioned.isCompleted) {
                    controller.setState(TunnelState.Connecting(EngineId.FPTN))
                    transitioned.complete(Unit)
                }
            }
        }
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions) {
                controller.setState(TunnelState.Disconnecting)
                launch {
                    if (actions.size == 1) allowFirstStart.await()
                    controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
                }
            },
            observer = EngineRuntimeConfigRestartObserver(emptySet()),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )
        val first = launch { coordinator.restartVpnIfRunning("first") }
        runCurrent()
        assertTrue(coordinator.restartVpnIfRunning("queued"))
        allowFirstStart.complete(Unit)
        runCurrent()

        assertTrue(transitioned.isCompleted)
        assertTrue(controller.state.value is TunnelState.Connecting)
        assertTrue(coordinator.restartInProgress())
        assertEquals(1, coordinator.restartQueue().size)
        if (newManualSwitch) controller.onSwitchingStarted(from = EngineId.FPTN, to = EngineId.WARP)
        first.cancelAndJoin()

        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
        if (newManualSwitch) {
            assertEquals(EngineId.WARP, controller.switching.value?.to)
            controller.onSwitchingFinished("test manual transition complete")
        } else {
            assertNull(controller.switching.value)
        }
        controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
        assertTrue(coordinator.restartVpnIfRunning("fresh"))
        assertEquals(2, actions.size)
    }

    @Test
    fun `cancelled restart clears ownership even when another caller holds the queue mutex`() = runTest {
        val actions = mutableListOf<String?>()
        val controller = TunnelController()
        controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
        val coordinator = RuntimeConfigRestartCoordinator(
            context = recordingContext(actions) {
                controller.setState(TunnelState.Disconnecting)
                if (actions.size > 1) launch { controller.setState(TunnelState.Connected(EngineId.FPTN, 51820)) }
            },
            observer = EngineRuntimeConfigRestartObserver(emptySet()),
            tunnelController = controller,
            settingsRepository = fakeSettingsRepository(),
        )
        val first = launch { coordinator.restartVpnIfRunning("first") }
        runCurrent()
        assertTrue(coordinator.restartVpnIfRunning("queued"))

        val mutex = coordinator.restartMutex()
        mutex.lock()
        try {
            first.cancel()
            runCurrent()
        } finally {
            mutex.unlock()
        }
        first.join()
        assertTrue(coordinator.restartQueue().isEmpty())
        assertFalse(coordinator.restartInProgress())
        assertNull(controller.switching.value)
        controller.setState(TunnelState.Connected(EngineId.FPTN, 51820))
        assertTrue(coordinator.restartVpnIfRunning("fresh"))
        assertEquals(2, actions.size)
    }

    private fun RuntimeConfigRestartCoordinator.restartMutex(): Mutex {
        val field = javaClass.getDeclaredField("restartMutex")
        field.isAccessible = true
        return field.get(this) as Mutex
    }

    private fun recordingContext(
        actions: MutableList<String?>,
        serviceComponents: MutableList<String?>? = null,
        onStartService: () -> Unit = {},
    ): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun startService(intent: Intent): android.content.ComponentName? {
            actions += intent.action
            serviceComponents?.add(intent.component?.className)
            onStartService()
            return null
        }
    }

    private fun RuntimeConfigRestartCoordinator.restartQueue(): ArrayDeque<*> {
        val field = javaClass.getDeclaredField("restartQueue")
        field.isAccessible = true
        return field.get(this) as ArrayDeque<*>
    }

    private fun RuntimeConfigRestartCoordinator.restartInProgress(): Boolean {
        val field = javaClass.getDeclaredField("restartInProgress")
        field.isAccessible = true
        return field.getBoolean(this)
    }

    private fun TunnelController.setState(state: TunnelState) {
        val field = javaClass.getDeclaredField("_state")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val flow = field.get(this) as MutableStateFlow<TunnelState>
        flow.value = state
    }

    private fun runtimeProvider(
        engineId: EngineId,
        changes: MutableStateFlow<Any?>,
    ): EngineRuntimeConfigProvider = object : EngineRuntimeConfigProvider {
        override val engineId: EngineId = engineId
        override val changes = changes
        override val restartReason: String = "runtime changed"
    }

    private fun fakeSettingsRepository(): SettingsRepository = object : SettingsRepository {
        override val settings: Flow<SettingsModel> = MutableStateFlow(SettingsModel())
        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setTrafficMode(mode: TrafficMode) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
    }
}
