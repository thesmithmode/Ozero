package ru.ozero.app.ui.components

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test

class HomeSessionClockTest {
    @Test
    fun measuredUptimeUsesTheNewOriginBeforeTheFirstTickOfAReconnectedSession() {
        val state = HomeTrafficState()
        var now = 20_000L
        val first = HomeSessionElapsedClock(0L) { now }
        assertEquals(20_000L, state.sessionDurationMs(100_000L, first))
        state.updateClock(first)
        now = 26_000L
        val next = HomeSessionElapsedClock(25_000L) { now }
        assertEquals(1_000L, state.sessionDurationMs(100_000L, next))
        state.updateClock(next)
        assertEquals(1_000L, state.sessionDurationMs(0L, next))
    }

    @Test
    fun aSessionWithoutAMeasuredClockUsesItsOwnCalendarStart() {
        val state = HomeTrafficState()
        val measured = HomeSessionElapsedClock(-500L) { 2_000L }
        state.updateClock(measured)
        assertEquals(2_500L, state.sessionDurationMs(50_000L, measured))
        state.updateClock(null)
        state.nowMs = 55_000L
        assertEquals(5_000L, state.sessionDurationMs(50_000L, null))
        assertEquals(0L, state.sessionDurationMs(0L, null))
        assertEquals(0L, state.sessionDurationMs(60_000L, null))
    }

    @Test
    fun anEarlierClockReadingCannotProduceNegativeUptime() {
        val state = HomeTrafficState()
        val measured = HomeSessionElapsedClock(500L) { 200L }
        state.updateClock(measured)
        assertEquals(0L, state.sessionDurationMs(1_000L, measured))
    }
}
