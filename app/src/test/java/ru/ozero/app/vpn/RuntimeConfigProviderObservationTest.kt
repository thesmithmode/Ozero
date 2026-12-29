package ru.ozero.app.vpn

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeConfigProviderObservationTest : RuntimeConfigRestartObserverFixture() {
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

}
