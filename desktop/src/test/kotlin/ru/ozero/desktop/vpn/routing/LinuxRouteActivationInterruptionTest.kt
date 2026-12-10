package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxRouteActivationInterruptionTest {
    @Test
    fun `interrupted helper startup restores interrupt after retaining cleanup for retry`() {
        val startFailure = IllegalStateException("helper startup interrupted")
        val cleanupFailure = IllegalStateException("helper stop timed out")
        var cleanupAttempts = 0
        try {
            val failure = assertThrows(RouteConfigurationException::class.java) {
                activateLinuxRouteLease(
                    start = {
                        Thread.currentThread().interrupt()
                        throw startFailure
                    },
                    stop = {
                        assertFalse(Thread.currentThread().isInterrupted)
                        cleanupAttempts++
                        if (cleanupAttempts == 1) throw cleanupFailure
                    },
                )
            }

            assertEquals("Linux route activation failed and cleanup is incomplete; retry is required", failure.message)
            assertSame(startFailure, failure.cause)
            assertSame(cleanupFailure, startFailure.suppressed.single())
            assertTrue(Thread.currentThread().isInterrupted)

            Thread.interrupted()
            val pending = requireNotNull(failure.pendingCleanup)
            pending.close()
            pending.close()
            assertEquals(2, cleanupAttempts)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `unexpected helper startup failure is wrapped after successful rollback`() {
        val helperFailure = IllegalStateException("unexpected helper transport failure")
        var cleanupAttempts = 0

        val failure = assertThrows(RouteConfigurationException::class.java) {
            activateLinuxRouteLease(
                start = { throw helperFailure },
                stop = { cleanupAttempts++ },
            )
        }

        assertEquals("Linux route helper could not activate the lease; partial state was rolled back", failure.message)
        assertSame(helperFailure, failure.cause)
        assertEquals(1, cleanupAttempts)
        assertEquals(null, failure.pendingCleanup)
    }
}
