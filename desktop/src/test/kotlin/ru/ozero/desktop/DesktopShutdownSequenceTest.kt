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
    fun `interrupted stop restores the interrupt flag after all cleanup steps`() {
        val events = mutableListOf<String>()
        val sequence = DesktopShutdownSequence(
            stopPolicy = {
                events += "policy"
                true
            },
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
            assertEquals(listOf("policy", "second", "history:false"), events)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `preexisting interrupt does not skip shutdown steps and is restored afterward`() {
        val events = mutableListOf<String>()
        val sequence = DesktopShutdownSequence(
            stopPolicy = {
                events += "policy"
                true
            },
            stopEngines = listOf({
                events += "engine"
                true
            }),
            finishTrafficHistory = { stopped -> events += "history:$stopped" },
        )

        Thread.currentThread().interrupt()
        try {
            assertTrue(sequence.stop())
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("policy", "engine", "history:true"), events)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `failed policy stop still stops engines and records failed traffic history`() {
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
        assertTrue(engineStopped)
        assertEquals(true, historyFailed)
    }

    @Test
    fun `thrown policy and engine failures do not skip later cleanup`() {
        val events = mutableListOf<String>()
        val sequence = DesktopShutdownSequence(
            stopPolicy = {
                events += "policy"
                error("policy cleanup failed")
            },
            stopEngines = listOf(
                {
                    events += "first"
                    throw IllegalStateException("engine cleanup failed")
                },
                {
                    events += "second"
                    true
                },
            ),
            finishTrafficHistory = { stopped -> events += "history:$stopped" },
        )

        assertFalse(sequence.stop())
        assertEquals(listOf("policy", "first", "second", "history:false"), events)
    }

    @Test
    fun `interruption during history finalization is returned to the caller after engines stop`() {
        val events = mutableListOf<String>()
        val sequence = DesktopShutdownSequence(
            stopPolicy = { true },
            stopEngines = listOf({
                events += "engine"
                true
            }),
            finishTrafficHistory = { stopped ->
                events += "history:$stopped"
                throw InterruptedException("history flush interrupted")
            },
        )

        try {
            assertFalse(sequence.stop())
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(listOf("engine", "history:true"), events)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `traffic history exception makes shutdown incomplete after other cleanup succeeds`() {
        val events = mutableListOf<String>()
        val sequence = DesktopShutdownSequence(
            stopPolicy = {
                events += "policy"
                true
            },
            stopEngines = listOf({
                events += "engine"
                true
            }),
            finishTrafficHistory = {
                events += "history:true"
                throw IllegalStateException("history cleanup failed")
            },
        )

        assertFalse(sequence.stop())
        assertEquals(listOf("policy", "engine", "history:true"), events)
    }
}
