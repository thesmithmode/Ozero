package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceOrphanedWarpCleanupTest {
    @Test
    fun `retry reconciles orphaned WARP journal while no in-memory lease exists`() {
        val events = mutableListOf<String>()
        var journalPending = true
        var backendAttempts = 0
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan = error("recovery does not validate or install a profile")
            override fun install(configIni: String, tunnelName: String): AutoCloseable =
                error("recovery does not install a tunnel")
            override fun recover(tunnelName: String) {
                backendAttempts++
                events += "backend-recover-$backendAttempts:$tunnelName"
                if (backendAttempts == 1) error("SCM still reports the orphaned tunnel")
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) = Unit
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) {
                if (!journalPending) return
                events += "journal-recover"
                backend.recover("ozero123456789")
                journalPending = false
                events += "journal-clear"
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("No active lease is expected")
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
                override fun markActive(leaseId: UUID) = Unit
                override fun clear(leaseId: UUID) = Unit
            },
            warpJournal = warpJournal,
            warpBackend = backend,
        )

        assertThrows(IllegalStateException::class.java) {
            service.retryDisconnectedOwnerCleanup()
        }
        assertTrue(journalPending)
        assertEquals(1, backendAttempts)

        service.retryDisconnectedOwnerCleanup()
        service.retryDisconnectedOwnerCleanup()

        assertFalse(journalPending)
        assertEquals(2, backendAttempts)
        assertEquals(
            listOf(
                "journal-recover", "backend-recover-1:ozero123456789", "journal-recover",
                "backend-recover-2:ozero123456789", "journal-clear",
            ),
            events,
        )
    }
}
