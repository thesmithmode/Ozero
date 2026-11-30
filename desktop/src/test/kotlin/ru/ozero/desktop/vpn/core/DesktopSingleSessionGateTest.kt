package ru.ozero.desktop.vpn.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSingleSessionGateTest {
    @Test
    fun onlyOneEngineCanOwnTheDesktopSession() {
        val gate = DesktopSingleSessionGate()

        val warpLease = gate.acquire("WARP")

        assertNotNull(warpLease)
        assertNull(gate.acquire("SINGBOX"))
        assertTrue(gate.release(warpLease))
        assertNotNull(gate.acquire("SINGBOX"))
    }

    @Test
    fun staleLeaseCannotReleaseANewerSession() {
        val gate = DesktopSingleSessionGate()
        val oldLease = assertNotNull(gate.acquire("WARP"))
        assertTrue(gate.release(oldLease))
        val currentLease = assertNotNull(gate.acquire("WARP"))

        assertFalse(gate.release(oldLease))
        assertEquals(currentLease, gate.owner())
    }

    @Test
    fun idleReleaseWaitsForEverySessionAndOperationToFinish() {
        val gate = DesktopSingleSessionGate()
        val lease = assertNotNull(gate.acquire("FPTN"))

        assertFalse(gate.releaseIfIdle(lease, sessionsIdle = false))
        assertEquals(lease, gate.owner())
        assertTrue(gate.releaseIfIdle(lease, sessionsIdle = true))
        assertNull(gate.owner())
    }

    @Test
    fun staleIdleObservationCannotReleaseANewerLease() {
        val gate = DesktopSingleSessionGate()
        val oldLease = assertNotNull(gate.acquire("WARP"))
        assertTrue(gate.release(oldLease))
        val currentLease = assertNotNull(gate.acquire("FPTN"))

        assertFalse(gate.releaseIfIdle(oldLease, sessionsIdle = true))
        assertEquals(currentLease, gate.owner())
    }
}
