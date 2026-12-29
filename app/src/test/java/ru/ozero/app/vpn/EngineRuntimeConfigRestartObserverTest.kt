package ru.ozero.app.vpn

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class EngineRuntimeConfigRestartObserverTest : RuntimeConfigRestartObserverFixture() {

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

}
