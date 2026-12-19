package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.TimeUnit

class WindowsPipeAvailabilityTest {
    @Test
    fun `interruption during default retry delay prevents a second pipe attempt`() {
        var attempts = 0
        try {
            assertThrows(InterruptedException::class.java) {
                WindowsPipeAvailability.await(
                    timeoutMillis = 500,
                    wait = {
                        attempts++
                        Thread.currentThread().interrupt()
                        WindowsPipeWaitResult(false, 2)
                    },
                    nowNanos = { 0L },
                )
            }
            assertEquals(1, attempts)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `file not found retries until the service publishes a pipe`() {
        var now = 0L
        var attempts = 0
        WindowsPipeAvailability.await(
            timeoutMillis = 500,
            wait = {
                attempts++
                if (attempts == 1) WindowsPipeWaitResult(false, 2) else WindowsPipeWaitResult(true, 0)
            },
            nowNanos = { now },
            sleepNanos = { nanos -> now += nanos },
        )

        assertEquals(2, attempts)
    }

    @Test
    fun `persistent file not found stops at the monotonic deadline`() {
        var now = 0L
        var attempts = 0

        assertThrows(IllegalStateException::class.java) {
            WindowsPipeAvailability.await(
                timeoutMillis = 120,
                wait = {
                    attempts++
                    WindowsPipeWaitResult(false, 2)
                },
                nowNanos = { now },
                sleepNanos = { nanos -> now += nanos },
            )
        }

        assertEquals(3, attempts)
        assertTrue(now <= TimeUnit.MILLISECONDS.toNanos(120))
    }

    @Test
    fun `semaphore timeout fails without retry`() {
        var attempts = 0

        assertThrows(IllegalStateException::class.java) {
            WindowsPipeAvailability.await(
                timeoutMillis = 500,
                wait = {
                    attempts++
                    WindowsPipeWaitResult(false, 121)
                },
                nowNanos = { 0L },
                sleepNanos = { error("timeout result must not be retried") },
            )
        }

        assertEquals(1, attempts)
    }

    @Test
    fun `hard win32 error fails without retry`() {
        var attempts = 0

        assertThrows(IllegalStateException::class.java) {
            WindowsPipeAvailability.await(
                timeoutMillis = 500,
                wait = {
                    attempts++
                    WindowsPipeWaitResult(false, 5)
                },
                nowNanos = { 0L },
                sleepNanos = { error("hard failure must not be retried") },
            )
        }

        assertEquals(1, attempts)
    }
}
