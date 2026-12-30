package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceWarpActivationJournalFailureTest {
    @Test
    fun `WARP activation journal failure closes installed resources before clearing both write ahead records`() {
        val events = mutableListOf<String>()
        val stages = mutableListOf<WindowsWarpStartupStage>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        )
        val networkJournal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "route-pending"
            }
            override fun markActive(leaseId: UUID) {
                events += "route-active"
            }
            override fun clear(leaseId: UUID) {
                events += "route-clear"
            }
        }
        val warpJournal = failingWarpActivationJournal(events)
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) = plan.copy(interfaceName = tunnelName, egressOnly = egressOnly, bypassLan = bypassLan)

            override fun install(configIni: String, tunnelName: String): AutoCloseable = AutoCloseable {
                events += "tunnel-close"
            }

            override fun recover(tunnelName: String) = error("Installed tunnel handle must be closed directly")
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "route-activate"
                    return AutoCloseable { events += "route-close" }
                }
            },
            journal = networkJournal,
            warpJournal = warpJournal,
            warpBackend = backend,
        )

        val failure = assertThrows(IOException::class.java) {
            service.startWarp(
                caller,
                UUID.randomUUID(),
                "synthetic profile",
                bypassLan = false,
                egressOnly = false,
                onStartupStage = { stages += it },
            )
        }

        assertEquals("WARP active state could not be persisted", failure.message)
        assertActivationCleanupEvents(events)
        assertEquals(
            listOf(
                WindowsWarpStartupStage.WARP_ACTIVATION_JOURNAL_STARTED,
                WindowsWarpStartupStage.FAILED_WARP_ACTIVATION_JOURNAL,
                WindowsWarpStartupStage.FAILURE_CLEANUP_STARTED,
                WindowsWarpStartupStage.FAILURE_CLEANUP_COMPLETE,
            ),
            stages.takeLast(4),
        )
    }

    @Test
    fun `egress startup cleanup retry does not close tunnel twice or clear absent route journal`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val leaseId = UUID.randomUUID()
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = emptyList(),
            bypassRoutes = listOf("192.0.2.1/32"),
            egressOnly = true,
        )
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = error("no routes")
            override fun markActive(leaseId: UUID) = error("no routes")
            override fun clear(leaseId: UUID) = error("no route journal")
        }
        var failClear = true
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = throw IOException("activation failed")
            override fun clearWarp(leaseId: UUID) {
                events += "clear"
                if (failClear) {
                    failClear = false
                    throw IOException("clear failed")
                }
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) = plan.copy(interfaceName = tunnelName, egressOnly = egressOnly, bypassLan = bypassLan)
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "close" }
            override fun recover(tunnelName: String) = error("installed handle exists")
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("no routes")
            },
            journal = journal,
            warpJournal = warpJournal,
            warpBackend = backend,
        )
        assertThrows(IOException::class.java) {
            service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        }
        service.stop(caller, leaseId)
        assertEquals(listOf("close", "clear", "clear"), events)
    }

    private fun failingWarpActivationJournal(events: MutableList<String>): WindowsWarpTunnelJournal =
        object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
                events += "warp-pending"
            }
            override fun markWarpActive(leaseId: UUID) {
                events += "warp-active"
                throw IOException("WARP active state could not be persisted")
            }
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }

    private fun assertActivationCleanupEvents(events: List<String>) {
        assertEquals(
            listOf(
                "warp-pending", "route-pending", "route-activate", "route-active", "warp-active",
                "tunnel-close", "route-close", "warp-clear", "route-clear",
            ),
            events,
        )
    }
}
