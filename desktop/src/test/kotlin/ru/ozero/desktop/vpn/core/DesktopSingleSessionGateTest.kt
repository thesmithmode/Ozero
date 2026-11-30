package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSingleSessionGateTest {
    @Test
    fun onlyOneEngineCanOwnTheDesktopSession() {
        val gate = DesktopSingleSessionGate()

        val warpLease = gate.acquire("WARP")

        val lease = requireNotNull(warpLease)
        assertNull(gate.acquire("SINGBOX"))
        assertTrue(gate.release(lease))
        assertNotNull(gate.acquire("SINGBOX"))
    }

    @Test
    fun staleLeaseCannotReleaseANewerSession() {
        val gate = DesktopSingleSessionGate()
        val oldLease = requireNotNull(gate.acquire("WARP"))
        assertTrue(gate.release(oldLease))
        val currentLease = requireNotNull(gate.acquire("WARP"))

        assertFalse(gate.release(oldLease))
        assertEquals(currentLease, gate.owner())
    }

    @Test
    fun idleReleaseWaitsForEverySessionAndOperationToFinish() {
        val gate = DesktopSingleSessionGate()
        val lease = requireNotNull(gate.acquire("FPTN"))

        assertFalse(gate.releaseIfIdle(lease, sessionsIdle = false))
        assertEquals(lease, gate.owner())
        assertTrue(gate.releaseIfIdle(lease, sessionsIdle = true))
        assertNull(gate.owner())
    }

    @Test
    fun staleIdleObservationCannotReleaseANewerLease() {
        val gate = DesktopSingleSessionGate()
        val oldLease = requireNotNull(gate.acquire("WARP"))
        assertTrue(gate.release(oldLease))
        val currentLease = requireNotNull(gate.acquire("FPTN"))

        assertFalse(gate.releaseIfIdle(oldLease, sessionsIdle = true))
        assertEquals(currentLease, gate.owner())
    }
}
