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
}
