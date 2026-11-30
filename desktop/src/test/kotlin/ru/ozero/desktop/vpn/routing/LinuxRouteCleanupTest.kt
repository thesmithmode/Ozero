package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxRouteCleanupTest {
    @Test
    fun `failed rollback remains available for retry`() {
        val startFailure = RouteConfigurationException("start failed")
        val cleanupFailure = IllegalStateException("cleanup failed")
        var attempts = 0

        val failure = assertThrows(RouteConfigurationException::class.java) {
            activateLinuxRouteLease(
                start = { throw startFailure },
                stop = {
                    attempts++
                    if (attempts == 1) throw cleanupFailure
                },
            )
        }

        assertSame(startFailure, failure.cause)
        assertSame(cleanupFailure, startFailure.suppressed.single())
        val lease = requireNotNull(failure.pendingCleanup)
        lease.close()
        lease.close()
        assertEquals(2, attempts)
    }

    @Test
    fun `successful rollback preserves the original failure`() {
        val startFailure = RouteConfigurationException("start failed")
        var attempts = 0

        val failure = assertThrows(RouteConfigurationException::class.java) {
            activateLinuxRouteLease(
                start = { throw startFailure },
                stop = { attempts++ },
            )
        }

        assertSame(startFailure, failure)
        assertNull(failure.pendingCleanup)
        assertEquals(1, attempts)
    }

    @Test
    fun `successful activation closes only once`() {
        var attempts = 0
        val lease = activateLinuxRouteLease(start = {}, stop = { attempts++ })

        lease.close()
        lease.close()

        assertEquals(1, attempts)
    }
}
