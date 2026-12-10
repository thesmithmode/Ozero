package ru.ozero.desktop.vpn.linux

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxHelperLeaseRecoveryRegistryTest {
    @Test
    fun `only broker failures that may own leases mark tracked leases orphaned`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val first = uuid()
        val second = uuid()
        registry.track(first)
        registry.track(second)
        registry.track(first)

        registry.brokerFailed(helperMayHaveOwnedLeases = false)
        assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        assertTrue(registry.contains(first))

        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        assertEquals(listOf(second, first), registry.orphanedInCleanupOrder())
    }

    @Test
    fun `successful recoveries are removed while the failed lease remains retryable`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val first = uuid()
        val second = uuid()
        val third = uuid()
        listOf(first, second, third).forEach(registry::track)
        registry.brokerFailed(helperMayHaveOwnedLeases = true)
        val recovered = mutableListOf<String>()

        assertThrows(IllegalStateException::class.java) {
            registry.recoverOrphaned { leaseId ->
                recovered += leaseId
                if (leaseId == second) error("transient recovery failure")
            }
        }

        assertEquals(listOf(third, second), recovered)
        assertEquals(listOf(second, first), registry.orphanedInCleanupOrder())
        assertFalse(registry.contains(third))
        assertTrue(registry.contains(second))
        assertTrue(registry.contains(first))

        registry.recoverOrphaned { recovered += it }

        assertEquals(listOf(third, second, second, first), recovered)
        assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
        listOf(first, second, third).forEach { assertFalse(registry.contains(it)) }
    }

    @Test
    fun `explicitly stopped leases are removed from both tracked and orphaned state`() {
        val registry = LinuxHelperLeaseRecoveryRegistry()
        val leaseId = uuid()
        registry.track(leaseId)
        registry.brokerFailed(helperMayHaveOwnedLeases = true)

        registry.stopped(leaseId)
        registry.stopped(leaseId)

        assertFalse(registry.contains(leaseId))
        assertEquals(emptyList<String>(), registry.orphanedInCleanupOrder())
    }

    private fun uuid() = UUID.randomUUID().toString()
}
