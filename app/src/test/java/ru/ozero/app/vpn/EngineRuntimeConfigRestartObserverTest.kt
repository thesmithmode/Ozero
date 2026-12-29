package ru.ozero.app.vpn

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import ru.ozero.app.di.SingboxModule
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.runtimeFingerprint
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EngineRuntimeConfigProvider
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import ru.ozero.enginesingbox.SingboxEngine
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxroom.dao.ProxyChainDao
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.entity.ProxyChainStep
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass")
class EngineRuntimeConfigRestartObserverTest {

    @Test
    fun `runtime edits invalidate attempt history even while idle`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Idle)
        var invalidations = 0
        newObserver().observeFlow(
            scope = observerScope(), changes = changes, engineId = EngineId.WARP,
            reason = "changed", state = state, restart = { true },
            onConfigChanged = { invalidations++ },
        )
        runCurrent()
        assertEquals(0, invalidations)
        changes.value = "changed"
        runCurrent()
        assertEquals(1, invalidations)
    }

    private val dispatcher = StandardTestDispatcher()
    private val singboxSelectedProfileKey = longPreferencesKey("singbox_selected_profile_id")
    private val singboxBeanKey = byteArrayPreferencesKey("singbox_vless_bean")

    @BeforeEach
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @AfterEach
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `observeFlow drops initial emission and restarts only active engine`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.WARP, 0))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.WARP,
            reason = "warp changed",
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-2"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        changes.value = "runtime-3"
        runCurrent()

        assertEquals(listOf("warp changed"), restarts)
    }

    @Test
    fun `observeFlow keeps old baseline when restart reports failure`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.WARP, 0))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.WARP,
            reason = "warp changed",
            state = state,
            restart = {
                restarts += it
                false
            },
        )
        runCurrent()

        changes.value = "runtime-2"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()
        changes.value = "runtime-3"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.WARP, 0)
        runCurrent()
        changes.value = "runtime-2"
        runCurrent()

        assertEquals(listOf("warp changed", "warp changed"), restarts)
    }

    @Test
    fun `observeFlow can include starting states for WARP and FPTN`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.WARP))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.WARP,
            reason = "warp changed",
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-2"
        runCurrent()

        assertEquals(listOf("warp changed"), restarts)
    }

    @Test
    fun `observeFlow can include connecting state`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.WARP))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.WARP,
            reason = "warp changed",
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-2"
        runCurrent()

        assertEquals(listOf("warp changed"), restarts)
    }

    @Test
    fun `observeFlow excludes starting states for FPTN hydration`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("synthetic-default")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.FPTN))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            adoptedBaselineFrom = "synthetic-default",
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "persisted-config"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()
        changes.value = "post-connected-edit"
        runCurrent()

        assertEquals(listOf("fptn changed"), restarts)
    }

    @Test
    fun `observeFlow replays FPTN runtime edit after startup reaches connected`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.FPTN))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-edit"
        runCurrent()
        assertTrue(restarts.isEmpty())

        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()

        assertEquals(listOf("fptn changed"), restarts)
    }

    @Test
    fun `observeFlow replays latest FPTN runtime edit after startup reaches connected`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.FPTN))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-edit-1"
        runCurrent()
        changes.value = "runtime-edit-2"
        runCurrent()
        assertTrue(restarts.isEmpty())

        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()

        assertEquals(listOf("fptn changed"), restarts)
    }

    @Test
    fun `observeFlow retries pending replay when restart fails after startup connects`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.FPTN))
        val restarts = mutableListOf<String>()
        var restartOk = false

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                restartOk
            },
        )
        runCurrent()

        changes.value = "runtime-edit"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()
        restartOk = true
        state.value = TunnelState.Connected(EngineId.FPTN, 1)
        runCurrent()

        assertEquals(listOf("fptn changed", "fptn changed"), restarts)
    }

    @Test
    fun `observeFlow clears pending FPTN replay when startup edit is reverted`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.FPTN))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-edit"
        runCurrent()
        changes.value = "initial"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()

        assertTrue(restarts.isEmpty())
    }

    @Test
    fun `observeFlow drops pending FPTN replay when startup returns idle before connected`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.FPTN))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-edit"
        runCurrent()
        state.value = TunnelState.Idle
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()

        assertTrue(restarts.isEmpty())
    }

    @Test
    fun `observeFlow drops stale FPTN replay when startup leaves FPTN before connected`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.FPTN))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-edit"
        runCurrent()
        state.value = TunnelState.Failed(EngineId.FPTN, "startup failed")
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()

        assertTrue(restarts.isEmpty())
    }

    @Test
    fun `observeFlow adopts FPTN synthetic default to persisted baseline without restart`() = runTest(dispatcher) {
        val default = FptnConfig().runtimeFingerprint()
        val persisted = FptnConfig(token = "persisted-token").runtimeFingerprint()
        val edited = FptnConfig(token = "edited-token").runtimeFingerprint()
        val changes = MutableStateFlow<Any?>(default)
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.FPTN, 0))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            adoptedBaselineFrom = default,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = persisted
        runCurrent()
        changes.value = edited
        runCurrent()

        assertEquals(listOf("fptn changed"), restarts)
    }

    @Test
    fun `observeFlow restarts on first FPTN edit when baseline starts at default`() = runTest(dispatcher) {
        val default = FptnConfig().runtimeFingerprint()
        val persisted = FptnConfig(token = "persisted-token").runtimeFingerprint()
        val changes = MutableStateFlow<Any?>(default)
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.FPTN, 0))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.FPTN,
            reason = "fptn changed",
            includeStarting = false,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = persisted
        runCurrent()

        assertEquals(listOf("fptn changed"), restarts)
    }

    @Test
    fun `observeFlow excludes starting states for singbox profile writes`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.SINGBOX))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.SINGBOX,
            reason = "singbox changed",
            includeStarting = false,
            replayAfterStarting = false,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-2"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.SINGBOX, 1080)
        runCurrent()
        changes.value = "runtime-3"
        runCurrent()

        assertEquals(listOf("singbox changed"), restarts)
    }

    @Test
    fun `observeFlow replays WARP slot edit made while startup is still connecting`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("slot-before-start")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.WARP))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.WARP,
            reason = "warp changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "slot-edited-during-start"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.WARP, 0)
        runCurrent()

        assertEquals(listOf("warp changed"), restarts)
    }

    @Test
    fun `observeFlow replays Singbox profile edit made while startup is still probing`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("profile-before-start")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.SINGBOX))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.SINGBOX,
            reason = "singbox changed",
            includeStarting = false,
            replayAfterStarting = true,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "profile-edited-during-start"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.SINGBOX, 1080)
        runCurrent()

        assertEquals(listOf("singbox changed"), restarts)
    }

    @Test
    fun `start wires provider options into runtime observation`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("default")
        val state = MutableStateFlow<TunnelState>(TunnelState.Probing(EngineId.FPTN))
        val restarts = mutableListOf<String>()
        val provider = fakeProvider(
            providerEngineId = EngineId.FPTN,
            configChanges = changes,
            providerIncludeStarting = false,
            providerReplayAfterStarting = true,
            providerAdoptedBaselineFrom = "default",
            providerRestartReason = "provider reason",
        )

        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "persisted"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()
        changes.value = "edited"
        runCurrent()

        assertEquals(listOf("provider reason"), restarts)
    }

    @Test
    fun `start observes provider changes without Android lifecycle`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.WARP, 0))
        val restarts = mutableListOf<String>()
        val provider = fakeProvider(
            providerEngineId = EngineId.WARP,
            configChanges = changes,
            providerIncludeStarting = true,
            providerReplayAfterStarting = false,
            providerAdoptedBaselineFrom = null,
            providerRestartReason = "provider reason",
        )

        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "runtime-2"
        runCurrent()

        assertEquals(listOf("provider reason"), restarts)
    }

    @Test
    fun `start observes multiple providers independently`() = runTest(dispatcher) {
        val warpChanges = MutableStateFlow<Any?>("warp-initial")
        val fptnChanges = MutableStateFlow<Any?>("fptn-initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.WARP, 0))
        val restarts = mutableListOf<String>()
        val warpProvider = fakeProvider(
            providerEngineId = EngineId.WARP,
            configChanges = warpChanges,
            providerIncludeStarting = true,
            providerReplayAfterStarting = false,
            providerAdoptedBaselineFrom = null,
            providerRestartReason = "warp reason",
        )
        val fptnProvider = fakeProvider(
            providerEngineId = EngineId.FPTN,
            configChanges = fptnChanges,
            providerIncludeStarting = true,
            providerReplayAfterStarting = false,
            providerAdoptedBaselineFrom = null,
            providerRestartReason = "fptn reason",
        )

        EngineRuntimeConfigRestartObserver(setOf(warpProvider, fptnProvider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        warpChanges.value = "warp-runtime-2"
        runCurrent()
        fptnChanges.value = "fptn-runtime-2"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        fptnChanges.value = "fptn-runtime-3"
        runCurrent()

        assertEquals(listOf("warp reason", "fptn reason"), restarts)
    }

    @Test
    fun `observeFlow updates baseline while inactive without replay`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.WARP, 0))
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.SINGBOX,
            reason = "singbox changed",
            includeStarting = false,
            replayAfterStarting = false,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "inactive-edit"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.SINGBOX, 1080)
        runCurrent()
        changes.value = "active-edit"
        runCurrent()

        assertEquals(listOf("singbox changed"), restarts)
    }

    @Test
    fun `observeFlow updates baseline while idle without replay`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Idle)
        val restarts = mutableListOf<String>()

        newObserver().observeFlow(
            scope = observerScope(),
            changes = changes,
            engineId = EngineId.WARP,
            reason = "warp changed",
            includeStarting = true,
            replayAfterStarting = false,
            state = state,
            restart = {
                restarts += it
                true
            },
        )
        runCurrent()

        changes.value = "idle-edit"
        runCurrent()
        state.value = TunnelState.Connected(EngineId.WARP, 0)
        runCurrent()
        changes.value = "connected-edit"
        runCurrent()

        assertEquals(listOf("warp changed"), restarts)
    }

    @Test
    fun `runtime observer stays generic while composition root wires engine providers`() {
        val mainActivity = readSource("src/main/java/ru/ozero/app/MainActivity.kt")
        val observer = readSource("src/main/java/ru/ozero/app/vpn/EngineRuntimeConfigRestartObserver.kt")
        val app = readSource("src/main/java/ru/ozero/app/OzeroApp.kt")
        val coordinator = readSource("src/main/java/ru/ozero/app/vpn/RuntimeConfigRestartCoordinator.kt")

        assertTrue(mainActivity.contains("EngineRuntimeConfigRestartObserver").not())
        assertTrue(app.contains("runtimeConfigRestartCoordinator.start(appScope)"))
        assertTrue(coordinator.contains("EngineRuntimeConfigRestartObserver"))
        assertTrue(coordinator.contains("tunnelController.state"))
        assertTrue(coordinator.contains("ACTION_RESTART_RUNTIME_CONFIG"))
        assertTrue(coordinator.contains("context.startService("))
        assertTrue(coordinator.contains("startForegroundService").not())
        assertTrue(coordinator.contains("TunnelState.Disconnecting"))
        assertTrue(coordinator.contains("TunnelState.Probing"))
        assertTrue(coordinator.contains("onSwitchingFinished(\"runtime config restart connected\")"))
        assertTrue(coordinator.contains("abortQueuedRestarts()"))
        assertTrue(coordinator.contains("restartQueue.clear()"))
        assertTrue(coordinator.contains("restartInProgress = false"))
        assertTrue(observer.contains("EngineRuntimeConfigProvider"))
        assertTrue(observer.contains("flowWithLifecycle").not())
        assertTrue(observer.contains("private data class ObserveState"))
        assertTrue(observer.contains("\nprivate fun activeEngine("))
        assertTrue(observer.contains("\nprivate fun startingEngine("))
        assertTrue(observer.contains("\nprivate fun connectedEngine("))
        assertTrue((mainActivity + observer).contains("WarpConfigSlotStore").not())
        assertTrue((mainActivity + observer).contains("FptnConfigStore").not())
        assertTrue((mainActivity + observer).contains("SingboxProbeService").not())

        val diSources = listOf(
            "src/main/java/ru/ozero/app/di/WarpModule.kt",
            "src/main/java/ru/ozero/app/di/FptnModule.kt",
            "src/main/java/ru/ozero/app/di/SingboxModule.kt",
        ).joinToString("\n") { readSource(it) }
        assertTrue(diSources.contains("EngineRuntimeConfigProvider"))
        assertTrue(diSources.contains("override val adoptedBaselineFrom = null"))
    }

    @Test
    fun `singbox runtime provider fingerprints chain and profile dao changes`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(2)),
                proxyProfile(id = 3, blob = byteArrayOf(3)),
            ),
        )
        val chain = MutableStateFlow(
            listOf(
                ProxyChainStep(id = 1, profileId = 2, userOrder = 0),
                ProxyChainStep(id = 2, profileId = 3, userOrder = 1),
            ),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        chain.value = listOf(
            ProxyChainStep(id = 2, profileId = 3, userOrder = 0),
            ProxyChainStep(id = 1, profileId = 2, userOrder = 1),
        )
        val reordered = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(1)),
            proxyProfile(id = 2, blob = byteArrayOf(9)),
            proxyProfile(id = 3, blob = byteArrayOf(3)),
        )
        val profileChanged = provider.changes.first()

        assertNotEquals(baseline, reordered)
        assertNotEquals(reordered, profileChanged)
    }

    @Test
    fun `singbox runtime provider emits new fingerprint for active chain order and profile blob changes`() =
        runTest(dispatcher) {
            val prefs = MutableStateFlow<Preferences>(
                mutablePreferencesOf(
                    singboxSelectedProfileKey to 1L,
                    singboxBeanKey to byteArrayOf(1),
                ),
            )
            val profiles = MutableStateFlow(
                listOf(
                    proxyProfile(id = 1, blob = byteArrayOf(1)),
                    proxyProfile(id = 2, blob = byteArrayOf(2)),
                    proxyProfile(id = 3, blob = byteArrayOf(3)),
                ),
            )
            val chain = MutableStateFlow(
                listOf(
                    ProxyChainStep(id = 1, profileId = 2, userOrder = 0),
                    ProxyChainStep(id = 2, profileId = 3, userOrder = 1),
                ),
            )
            val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
                dataStore = flowDataStore(prefs),
                profileDao = fakeProfileDao(profiles),
                proxyChainDao = fakeProxyChainDao(chain),
                settingsRepository = staticSettingsRepository(),
            )

            val baseline = provider.changes.first()
            chain.value = listOf(
                ProxyChainStep(id = 2, profileId = 3, userOrder = 0),
                ProxyChainStep(id = 1, profileId = 2, userOrder = 1),
            )
            val reordered = provider.changes.first()
            profiles.value = listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(9)),
                proxyProfile(id = 3, blob = byteArrayOf(3)),
            )
            val profileChanged = provider.changes.first()

            assertNotEquals(baseline, reordered)
            assertNotEquals(reordered, profileChanged)
        }

    @Test
    fun `singbox runtime provider uses selected profile row blob over stale BEAN_KEY`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 2, blob = validSingboxBlob(2)),
            ),
        )
        val chain = MutableStateFlow(emptyList<ProxyChainStep>())
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(9)),
            proxyProfile(id = 2, blob = byteArrayOf(2)),
        )
        val selectedProfileUpdated = provider.changes.first()

        assertNotEquals(baseline, selectedProfileUpdated)
    }

    @Test
    fun `singbox metadata refresh causes no restart and runtime refresh causes exactly one`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
        val profiles = MutableStateFlow(listOf(proxyProfile(id = 1, blob = namedSingboxBlob("Original"))))
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
        val restarts = mutableListOf<String>()
        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = { reason -> restarts.add(reason).let { true } },
        )
        runCurrent()

        profiles.value = listOf(proxyProfile(id = 1, blob = namedSingboxBlob("Renamed")))
        runCurrent()
        profiles.value = listOf(proxyProfile(id = 1, blob = validSingboxBlob(2)))
        runCurrent()

        assertEquals(listOf("${provider.restartReason} profileId=1"), restarts)
    }

    @Test
    fun `connected manual profile A switches through restart to config B`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 2, blob = validSingboxBlob(2)),
            ),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
        val connectedProfileIds = mutableListOf(1L)
        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                val config = provider.changes.first() as SingboxRuntimeFingerprint
                connectedProfileIds += requireNotNull(config.selectedProfileId)
                true
            },
        )
        runCurrent()

        prefs.value = mutablePreferencesOf(singboxSelectedProfileKey to 2L)
        runCurrent()

        assertEquals(listOf(1L, 2L), connectedProfileIds)
    }

    @Test
    fun `connected manual profile rapid B then C converges on config C`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 2, blob = validSingboxBlob(2)),
                proxyProfile(id = 3, blob = validSingboxBlob(3)),
            ),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )
        val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
        val connectedProfileIds = mutableListOf(1L)
        EngineRuntimeConfigRestartObserver(setOf(provider)).start(
            scope = observerScope(),
            exceptionHandler = CoroutineExceptionHandler { _, _ -> },
            state = state,
            restart = {
                val config = provider.changes.first() as SingboxRuntimeFingerprint
                connectedProfileIds += requireNotNull(config.selectedProfileId)
                true
            },
        )
        runCurrent()

        prefs.value = mutablePreferencesOf(singboxSelectedProfileKey to 2L)
        prefs.value = mutablePreferencesOf(singboxSelectedProfileKey to 3L)
        runCurrent()

        assertEquals(3L, connectedProfileIds.last())
    }

    @Test
    fun `singbox selected deletion suppresses incomplete Room snapshot and restarts once after selection clears`() =
        runTest(dispatcher) {
            val prefs = MutableStateFlow<Preferences>(mutablePreferencesOf(singboxSelectedProfileKey to 1L))
            val profiles = MutableStateFlow(listOf(proxyProfile(id = 1, blob = validSingboxBlob(1))))
            val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
                dataStore = flowDataStore(prefs),
                profileDao = fakeProfileDao(profiles),
                proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
                settingsRepository = staticSettingsRepository(),
            )
            val state = MutableStateFlow<TunnelState>(TunnelState.Connected(EngineId.SINGBOX, 1080))
            val restarts = mutableListOf<String>()
            EngineRuntimeConfigRestartObserver(setOf(provider)).start(
                scope = observerScope(),
                exceptionHandler = CoroutineExceptionHandler { _, _ -> },
                state = state,
                restart = { reason -> restarts.add(reason).let { true } },
            )
            runCurrent()

            profiles.value = emptyList()
            runCurrent()
            assertTrue(restarts.isEmpty())
            prefs.value = mutablePreferencesOf()
            runCurrent()

            assertEquals(listOf("${provider.restartReason} profileId=unknown"), restarts)
        }

    @Test
    fun `singbox runtime provider resolves selected profile from dao when flow cache misses`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(proxyProfile(id = 2, blob = byteArrayOf(2))),
        )
        val profileDao = fakeProfileDao(
            flow = profiles,
            lookupById = { id -> proxyProfile(id = id, blob = byteArrayOf(9)) },
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = profileDao,
            proxyChainDao = fakeProxyChainDao(MutableStateFlow(emptyList())),
            settingsRepository = staticSettingsRepository(),
        )

        val fingerprint = provider.changes.first()

        assertEquals(
            SingboxRuntimeFingerprint(
                selectedProfileId = 1L,
                selectedProfile = RuntimeProfilePayload(1L, 0, listOf(9.toByte())),
                autoSelectProfiles = emptyList(),
                chainProfiles = emptyList(),
                dnsServers = emptyList(),
                ipv6Enabled = false,
            ),
            fingerprint,
        )
    }

    @Test
    fun `singbox runtime provider ignores unrelated profile changes in manual mode`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(
                singboxSelectedProfileKey to 1L,
                singboxBeanKey to byteArrayOf(1),
            ),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(2)),
                proxyProfile(id = 9, blob = byteArrayOf(9)),
            ),
        )
        val chain = MutableStateFlow(
            listOf(ProxyChainStep(id = 1, profileId = 2, userOrder = 0)),
        )
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(1)),
            proxyProfile(id = 2, blob = byteArrayOf(2)),
            proxyProfile(id = 9, blob = byteArrayOf(7)),
        )
        val unrelatedChanged = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = byteArrayOf(1)),
            proxyProfile(id = 2, blob = byteArrayOf(8)),
            proxyProfile(id = 9, blob = byteArrayOf(7)),
        )
        val activeChainChanged = provider.changes.first()

        assertEquals(baseline, unrelatedChanged)
        assertNotEquals(unrelatedChanged, activeChainChanged)
    }

    @Test
    fun `singbox runtime provider keeps auto select profile order in fingerprint`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(singboxSelectedProfileKey to SingboxEngine.SELECTED_AUTO),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = byteArrayOf(1)),
                proxyProfile(id = 2, blob = byteArrayOf(2)),
            ),
        )
        val chain = MutableStateFlow(emptyList<ProxyChainStep>())
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 2, blob = validSingboxBlob(2)),
            proxyProfile(id = 1, blob = validSingboxBlob(1)),
        )
        val reordered = provider.changes.first()

        assertNotEquals(baseline, reordered)
    }

    @Test
    fun `warp runtime provider ignores active slot change while starting`() {
        val warpModule = readSource("src/main/java/ru/ozero/app/di/WarpModule.kt")

        assertTrue(warpModule.contains("override val includeStarting: Boolean = false"))
        assertTrue(warpModule.contains("override val replayAfterStarting: Boolean = false"))
    }

    @Test
    fun `singbox runtime provider replays startup edits after connected`() {
        val singboxModule = readSource("src/main/java/ru/ozero/app/di/SingboxModule.kt")

        assertTrue(singboxModule.contains("override val includeStarting: Boolean = false"))
        assertTrue(singboxModule.contains("override val replayAfterStarting: Boolean = true"))
    }

    @Test
    fun `singbox runtime provider includes every profile only in auto select mode`() = runTest(dispatcher) {
        val prefs = MutableStateFlow<Preferences>(
            mutablePreferencesOf(singboxSelectedProfileKey to SingboxEngine.SELECTED_AUTO),
        )
        val profiles = MutableStateFlow(
            listOf(
                proxyProfile(id = 1, blob = validSingboxBlob(1)),
                proxyProfile(id = 9, blob = validSingboxBlob(9)),
            ),
        )
        val chain = MutableStateFlow(emptyList<ProxyChainStep>())
        val provider = SingboxModule.provideSingboxRuntimeConfigProvider(
            dataStore = flowDataStore(prefs),
            profileDao = fakeProfileDao(profiles),
            proxyChainDao = fakeProxyChainDao(chain),
            settingsRepository = staticSettingsRepository(),
        )

        val baseline = provider.changes.first()
        profiles.value = listOf(
            proxyProfile(id = 1, blob = validSingboxBlob(1)),
            proxyProfile(id = 9, blob = validSingboxBlob(7)),
        )
        val anyProfileChanged = provider.changes.first()

        assertNotEquals(baseline, anyProfileChanged)
    }

    private fun readSource(path: String): String =
        java.io.File(
            System.getProperty("user.dir") ?: ".",
            path,
        ).readText()

    private fun flowDataStore(flow: MutableStateFlow<Preferences>): DataStore<Preferences> =
        object : DataStore<Preferences> {
            override val data = flow

            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                val updated = transform(flow.value)
                flow.value = updated
                return updated
            }
        }

    private fun staticSettingsRepository(): SettingsRepository = object : SettingsRepository {
        override val settings: Flow<SettingsModel> = MutableStateFlow(SettingsModel.DEFAULT)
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

    private fun fakeProfileDao(
        flow: MutableStateFlow<List<ProxyProfile>>,
        lookupById: (Long) -> ProxyProfile? = { id -> flow.value.firstOrNull { it.id == id } },
    ): ProxyProfileDao =
        object : ProxyProfileDao {
            override suspend fun insert(profile: ProxyProfile): Long = profile.id
            override suspend fun insertAll(profiles: List<ProxyProfile>) = Unit
            override suspend fun insertAllIgnoringConflicts(profiles: List<ProxyProfile>): List<Long> =
                profiles.map { it.id.takeIf { id -> id != 0L } ?: 1L }
            override suspend fun getChainMembersForRefresh(groupId: Long) = emptyList<ProxyProfile>()
            override suspend fun getById(id: Long): ProxyProfile? = lookupById(id)
            override fun getByIdFlow(id: Long): Flow<ProxyProfile?> = flow.map { lookupById(id) }
            override fun getAllFlow() = flow
            override fun getAllLimitedFlow(limit: Int) = flow.map { it.take(limit) }
            override fun getAutoCandidatesFlow(limit: Int) = flow.map { it.sortedByAutoPriority().take(limit) }
            override fun getByGroupIdFlow(groupId: Long) = flow
            override fun getByGroupIdLimitedFlow(groupId: Long, limit: Int) =
                flow.map { profiles -> profiles.filter { it.groupId == groupId }.take(limit) }
            override suspend fun getByGroupId(groupId: Long): List<ProxyProfile> =
                flow.value.filter { it.groupId == groupId }
            override suspend fun getByGroupIdLimited(groupId: Long, limit: Int): List<ProxyProfile> =
                flow.value.filter { it.groupId == groupId }.take(limit)
            override suspend fun getAutoCandidatesByGroupId(groupId: Long, limit: Int): List<ProxyProfile> =
                flow.value.filter { it.groupId == groupId }.sortedByAutoPriority().take(limit)
            override suspend fun deleteByGroupId(groupId: Long) = Unit
            override suspend fun getIdsByGroupId(groupId: Long): List<Long> =
                flow.value.filter { it.groupId == groupId }.map { it.id }
            override suspend fun deleteByIds(ids: List<Long>) = Unit
            override suspend fun updateProbeResult(id: Long, latency: Int, probeError: String?, lastProbeAt: Long) =
                Unit
            override suspend fun updateProbeResultIfCurrent(
                id: Long,
                protocolType: Int,
                beanBlob: ByteArray,
                latency: Int,
                probeError: String?,
                lastProbeAt: Long,
            ): Int = 0
            override suspend fun countByGroupId(groupId: Long): Int = flow.value.count { it.groupId == groupId }
            override suspend fun update(profile: ProxyProfile) = Unit
            override suspend fun delete(profile: ProxyProfile) = Unit

            private fun List<ProxyProfile>.sortedByAutoPriority(): List<ProxyProfile> =
                sortedWith(
                    compareBy<ProxyProfile> {
                        when {
                            it.latencyMs >= 0 -> 0
                            it.latencyMs == -1 -> 1
                            else -> 2
                        }
                    }
                        .thenBy { if (it.latencyMs >= 0) it.latencyMs else it.userOrder }
                        .thenBy { it.groupId }
                        .thenBy { it.userOrder }
                        .thenBy { it.id },
                )
        }

    private fun fakeProxyChainDao(flow: MutableStateFlow<List<ProxyChainStep>>): ProxyChainDao =
        object : ProxyChainDao {
            override fun getAllFlow() = flow
            override suspend fun getAll(): List<ProxyChainStep> = flow.value
            override fun getEditorStepsFlow(): Nothing = error("No editor")
            override suspend fun deleteUnusedReferences() = Unit
            override suspend fun deleteSteps() {
                flow.value = emptyList()
            }
            override suspend fun deleteStepsByProfileIds(profileIds: Set<Long>) {
                flow.value = flow.value.filterNot { it.profileId in profileIds }
            }
            override suspend fun insertAll(steps: List<ProxyChainStep>) {
                flow.value = steps
            }
        }

    private fun proxyProfile(id: Long, blob: ByteArray): ProxyProfile =
        ProxyProfile(
            id = id,
            groupId = 1,
            name = "profile-$id",
            beanBlob = blob,
            protocolType = 0,
        )

    private fun validSingboxBlob(seed: Long): ByteArray = KryoSerializer.serialize(
        VLESSBean().apply {
            uuid = "12345678-1234-1234-1234-${seed.toString().padStart(12, '0')}"
            serverAddress = "s$seed.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

    private fun namedSingboxBlob(name: String): ByteArray = KryoSerializer.serialize(
        VLESSBean().apply {
            this.name = name
            uuid = "12345678-1234-1234-1234-123456789012"
            serverAddress = "server.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
        },
    )

    private fun newObserver() = EngineRuntimeConfigRestartObserver(
        providers = emptySet(),
    )

    private fun TestScope.observerScope(): CoroutineScope =
        CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))

    private fun fakeProvider(
        providerEngineId: EngineId,
        configChanges: MutableStateFlow<Any?>,
        providerIncludeStarting: Boolean,
        providerReplayAfterStarting: Boolean,
        providerAdoptedBaselineFrom: Any?,
        providerRestartReason: String,
    ): EngineRuntimeConfigProvider = object : EngineRuntimeConfigProvider {
        override val engineId = providerEngineId
        override val changes = configChanges
        override val includeStarting = providerIncludeStarting
        override val replayAfterStarting = providerReplayAfterStarting
        override val adoptedBaselineFrom = providerAdoptedBaselineFrom
        override val restartReason = providerRestartReason
    }
}
