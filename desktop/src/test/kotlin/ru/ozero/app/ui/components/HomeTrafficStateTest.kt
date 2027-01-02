package ru.ozero.app.ui.components

import kotlin.test.Test
import kotlin.test.assertEquals

class HomeTrafficStateTest {
    @Test
    fun `session time stays nonnegative when the session or clock changes`() {
        val state = HomeTrafficState()
        state.nowMs = 10_000L
        assertEquals(0L, state.sessionDurationMs(0L))
        assertEquals(2_000L, state.sessionDurationMs(8_000L))
        assertEquals(0L, state.sessionDurationMs(12_000L))
        state.nowMs = 9_000L
        assertEquals(0L, state.sessionDurationMs(10_000L))
    }

    @Test
    fun elapsedSessionTimeUsesTheCurrentAnchorIndependentlyOfWallTime() {
        val state = HomeTrafficState()
        var elapsed = 10_000L
        val clock = HomeSessionElapsedClock(0L) { elapsed }
        state.nowMs = 100_000L
        assertEquals(10_000L, state.sessionDurationMs(90_000L, clock))
        state.updateClock(clock)
        elapsed += 5_000L
        state.nowMs -= 60_000L
        state.updateClock(clock)
        assertEquals(15_000L, state.sessionDurationMs(90_000L, clock))
        state.nowMs += 120_000L
        assertEquals(15_000L, state.sessionDurationMs(90_000L, clock))

        val replacement = HomeSessionElapsedClock(elapsed) { elapsed }
        assertEquals(0L, state.sessionDurationMs(90_000L, replacement))
        val negativeOrigin = HomeSessionElapsedClock(-5_000L) { 0L }
        assertEquals(5_000L, state.sessionDurationMs(90_000L, negativeOrigin))
    }
}
