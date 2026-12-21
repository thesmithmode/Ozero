package ru.ozero.app.ui

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId

class HomeEngineSelectionTest {
    @Test
    fun `runtime and switching follow home selection rules`() {
        val manual = EngineId.WARP
        val runtime = EngineId.SINGBOX
        val target = EngineId.BYEDPI
        for (phase in HomeEnginePhase.entries) {
            assertEquals(target, resolveHomeEngine(phase, runtime, target, manual))
        }
        assertEquals(manual, resolveHomeEngine(HomeEnginePhase.Idle, runtime, null, manual))
        assertEquals(manual, resolveHomeEngine(HomeEnginePhase.Disconnecting, runtime, null, manual))
        assertEquals(manual, resolveHomeEngine(HomeEnginePhase.Probing, null, null, manual))
        for (phase in listOf(HomeEnginePhase.Probing, HomeEnginePhase.Connecting, HomeEnginePhase.Connected, HomeEnginePhase.Failed)) {
            assertEquals(runtime, resolveHomeEngine(phase, runtime, null, manual))
            assertEquals(runtime, resolveHomeEngine(phase, runtime, null, null))
        }
        assertEquals(null, resolveHomeEngine(HomeEnginePhase.Idle, null, null, null))
    }
}
