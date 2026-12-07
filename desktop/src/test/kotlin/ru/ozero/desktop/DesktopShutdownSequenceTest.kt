package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopShutdownSequenceTest {
    @Test
    fun `failed engine cleanup is recorded and remaining engines are still stopped`() {
        val events = mutableListOf<String>()
        var historyFailed: Boolean? = null
        val sequence = DesktopShutdownSequence(
            stopPolicy = {
                events += "policy"
                true
            },
            stopEngines = listOf(
                {
                    events += "first"
                    false
                },
                {
                    events += "second"
                    true
                },
            ),
            finishTrafficHistory = { stopped -> historyFailed = !stopped },
        )

        assertFalse(sequence.stop())
        assertEquals(listOf("policy", "first", "second"), events)
        assertEquals(true, historyFailed)
    }

    @Test
    fun `shutdown can be retried after a stop operation fails`() {
        var attempts = 0
        val sequence = DesktopShutdownSequence(
            stopPolicy = { true },
            stopEngines = listOf({ ++attempts > 1 }),
            finishTrafficHistory = {},
        )

        assertFalse(sequence.stop())
        assertTrue(sequence.stop())
        assertEquals(2, attempts)
    }

    @Test
    fun `interrupted stop restores the interrupt flag and leaves later engines for retry`() {
        val events = mutableListOf<String>()
        val sequence = DesktopShutdownSequence(
            stopPolicy = { true },
            stopEngines = listOf(
                { throw InterruptedException("interrupted stop") },
                {
                    events += "second"
                    true
                },
            ),
            finishTrafficHistory = { stopped -> events += "history:$stopped" },
        )

        try {
            assertFalse(sequence.stop())
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("history:false"), events)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `failed policy stop prevents engine cleanup and records failed traffic history`() {
        var engineStopped = false
        var historyFailed: Boolean? = null
        val sequence = DesktopShutdownSequence(
            stopPolicy = { false },
            stopEngines = listOf {
                engineStopped = true
                true
            },
            finishTrafficHistory = { stopped -> historyFailed = !stopped },
        )

        assertFalse(sequence.stop())
        assertFalse(engineStopped)
        assertEquals(true, historyFailed)
    }
}
