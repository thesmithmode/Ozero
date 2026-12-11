package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsPipeAvailabilityBoundaryMatrixTest {
    @Test
    fun `wait timeout accepts only positive signed millisecond values`() {
        listOf(0L, -1L, Int.MAX_VALUE.toLong() + 1).forEach { timeout ->
            assertThrows(IllegalArgumentException::class.java) {
                WindowsPipeAvailability.await(timeout, wait = { error("must not wait") })
            }
        }
    }

    @Test
    fun `published pipe returns immediately without retry delay`() {
        var waitCalls = 0
        var sleepCalls = 0

        WindowsPipeAvailability.await(
            timeoutMillis = 1,
            wait = { remaining ->
                waitCalls++
                assertTrue(remaining in 1..1)
                WindowsPipeWaitResult(succeeded = true, errorCode = 0)
            },
            nowNanos = { 100L },
            sleepNanos = { sleepCalls++ },
        )

        assertEquals(1, waitCalls)
        assertEquals(0, sleepCalls)
    }

    @Test
    fun `missing pipe wait that consumes deadline does not sleep again`() {
        var waitCalls = 0
        var sleepCalls = 0
        val timeoutNanos = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(25)

        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsPipeAvailability.await(
                timeoutMillis = 25,
                wait = {
                    waitCalls++
                    WindowsPipeWaitResult(succeeded = false, errorCode = 2)
                },
                nowNanos = { if (waitCalls == 0) 10L else 10L + timeoutNanos },
                sleepNanos = { sleepCalls++ },
            )
        }

        assertEquals("Installed Ozero network service is unavailable (Win32 error 2)", failure.message)
        assertEquals(1, waitCalls)
        assertEquals(0, sleepCalls)
    }

    @Test
    fun `interrupted retry delay propagates without converting it to pipe unavailability`() {
        val interruption = InterruptedException("test interruption")
        val now = 0L
        var waitCalls = 0

        val failure = assertThrows(InterruptedException::class.java) {
            WindowsPipeAvailability.await(
                timeoutMillis = 100,
                wait = {
                    waitCalls++
                    WindowsPipeWaitResult(succeeded = false, errorCode = 2)
                },
                nowNanos = { now },
                sleepNanos = { throw interruption },
            )
        }

        assertEquals(interruption, failure)
        assertEquals(1, waitCalls)
    }
}
