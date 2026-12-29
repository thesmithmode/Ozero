package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxRouteCleanupTest {
    @Test
    fun `sing-box helper accepts only the supported address sets`() {
        val addresses = RoutePlan.SINGBOX_TUN_ADDRESSES
        assertEquals(true, isSupportedSingboxTunAddresses(addresses.take(1)))
        assertEquals(true, isSupportedSingboxTunAddresses(addresses))
        assertEquals(false, isSupportedSingboxTunAddresses(emptyList()))
        assertEquals(false, isSupportedSingboxTunAddresses(addresses.reversed()))
        assertEquals(false, isSupportedSingboxTunAddresses(listOf("10.89.0.2/30")))
    }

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
    fun `rollback rethrowing the startup error still allows cleanup retry`() {
        val shared = IllegalStateException("helper unavailable")
        var attempts = 0

        val failure = assertThrows(RouteConfigurationException::class.java) {
            activateLinuxRouteLease(
                start = { throw shared },
                stop = { if (++attempts == 1) throw shared },
            )
        }

        assertSame(shared, failure.cause)
        assertEquals(0, shared.suppressed.size)
        requireNotNull(failure.pendingCleanup).close()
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
    fun `successful rollback preserves invalid argument failure`() {
        val startFailure = IllegalArgumentException("invalid route")
        var attempts = 0

        val failure = assertThrows(IllegalArgumentException::class.java) {
            activateLinuxRouteLease(start = { throw startFailure }, stop = { attempts++ })
        }

        assertSame(startFailure, failure)
        assertEquals(1, attempts)
    }

    @Test
    fun `authorization cancellation does not issue a second privileged stop`() {
        val startFailure = RouteConfigurationException(
            "Authorization cancelled",
            helperDidNotRun = true,
        )
        var stopAttempts = 0

        val failure = assertThrows(RouteConfigurationException::class.java) {
            activateLinuxRouteLease(
                start = { throw startFailure },
                stop = { stopAttempts++ },
            )
        }

        assertSame(startFailure, failure)
        assertEquals(0, stopAttempts)
    }

    @Test
    fun `pkexec cancellation and execution failure indicate helper did not run`() {
        assertEquals(true, pkexecDidNotRunCommand(126))
        assertEquals(true, pkexecDidNotRunCommand(127))
        assertEquals(false, pkexecDidNotRunCommand(1))
        assertEquals(false, pkexecDidNotRunCommand(0))
    }

    @Test
    fun `successful activation closes only once`() {
        var attempts = 0
        val lease = activateLinuxRouteLease(start = {}, stop = { attempts++ })

        lease.close()
        lease.close()

        assertEquals(1, attempts)
    }

    @Test
    fun `FPTN helper lease exposes bounded UUID metadata without logging it`() {
        var closed = false
        val leaseId = "00000000-0000-0000-0000-000000000001"
        val lease = LinuxHelperLease(leaseId) { closed = true }

        assertEquals(leaseId, lease.leaseId)
        assertEquals("LinuxHelperLease([redacted])", lease.toString())
        lease.close()
        assertEquals(true, closed)
        assertThrows(IllegalArgumentException::class.java) {
            LinuxHelperLease("x".repeat(1_000)) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            LinuxHelperLease("x".repeat(36)) {}
        }
        assertThrows(IllegalArgumentException::class.java) {
            LinuxHelperLease("AAAAAAAA-0000-0000-0000-000000000001") {}
        }
    }
}
