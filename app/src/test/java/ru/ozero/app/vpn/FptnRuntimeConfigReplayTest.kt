package ru.ozero.app.vpn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginefptn.FptnConfig
import ru.ozero.enginefptn.runtimeFingerprint
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class FptnRuntimeConfigReplayTest : RuntimeConfigRestartObserverFixture() {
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

}
