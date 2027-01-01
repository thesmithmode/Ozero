package ru.ozero.app.vpn

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.commonvpn.TunnelState
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals

@OptIn(ExperimentalCoroutinesApi::class)
class RuntimeRestartStartupEditsTest : RuntimeConfigRestartObserverFixture() {
    @Test
    fun `two edits during startup produce one restart and the next edit still restarts`() = runTest(dispatcher) {
        val changes = MutableStateFlow<Any?>("initial")
        val state = MutableStateFlow<TunnelState>(TunnelState.Connecting(EngineId.FPTN))
        val applied = mutableListOf<Pair<TunnelState, Any?>>()
        val queuedScope = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler))
        newObserver().observeFlow(
            scope = queuedScope, changes = changes, engineId = EngineId.FPTN,
            reason = "fptn changed", includeStarting = false, replayAfterStarting = true,
            state = state,
            restart = {
                applied += state.value to changes.value
                true
            },
        )
        runCurrent()
        changes.value = "startup-edit"
        runCurrent()
        assertEquals(emptyList(), applied)

        changes.value = "connected-edit"
        state.value = TunnelState.Connected(EngineId.FPTN, 0)
        runCurrent()
        assertEquals(
            listOf<Pair<TunnelState, Any?>>(TunnelState.Connected(EngineId.FPTN, 0) to "connected-edit"),
            applied,
        )

        changes.value = "later-edit"
        runCurrent()
        assertEquals(
            listOf<Pair<TunnelState, Any?>>(
                TunnelState.Connected(EngineId.FPTN, 0) to "connected-edit",
                TunnelState.Connected(EngineId.FPTN, 0) to "later-edit",
            ),
            applied,
        )
    }
}
