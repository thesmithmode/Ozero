package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class WindowsNetworkServiceShutdownRecoveryTest {
    @Test
    fun `shutdown retries failed flow cleanup before closing routes and clearing journals`() {
        val events = mutableListOf<String>()
        var flowCloseAttempts = 0
        val routePlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero-warp", "149.154.175.50/32")),
        )
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {
                    events += "routes-close"
                }
            },
            journal = shutdownRouteJournal(events),
            flowBackend = WindowsWarpFlowLeaseBackend {
                AutoCloseable {
                    flowCloseAttempts++
                    events += "flow-close-$flowCloseAttempts"
                    if (flowCloseAttempts == 1) error("flow filter cleanup is pending")
                }
            },
            warpJournal = shutdownWarpJournal(events),
            warpBackend = object : WindowsWarpTunnelBackend {
                override fun validateAndBuildPlan(
                    configIni: String,
                    tunnelName: String,
                    bypassLan: Boolean,
                    egressOnly: Boolean,
                ): RoutePlan = routePlan.copy(interfaceName = tunnelName)

                override fun install(configIni: String, tunnelName: String): AutoCloseable {
                    events += "tunnel-install"
                    return AutoCloseable { events += "tunnel-close" }
                }

                override fun recover(tunnelName: String) = Unit
            },
        )
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val leaseId = UUID.randomUUID()
        service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = false)
        service.permitWarpFlow(
            caller = caller,
            leaseId = leaseId,
            flowId = UUID.randomUUID(),
            interfaceName = "ozero-warp",
            interfaceIndex = 12,
            localAddress = "192.0.2.10",
            localPort = 32123,
            remoteAddress = "149.154.175.50",
        )

        assertThrows(IllegalStateException::class.java) { service.stopForServiceShutdown() }
        assertEquals(
            listOf(
                "warp-persist", "tunnel-install", "routes-persist", "routes-active", "warp-active", "flow-close-1",
            ),
            events,
        )

        service.stopForServiceShutdown()
        service.stopForServiceShutdown()

        assertEquals(
            listOf(
                "warp-persist", "tunnel-install", "routes-persist", "routes-active", "warp-active",
                "flow-close-1", "flow-close-2", "tunnel-close", "routes-close", "routes-clear",
                "warp-clear",
            ),
            events,
        )
    }

    private fun shutdownRouteJournal(events: MutableList<String>): WindowsNetworkLeaseJournal =
        object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "routes-persist"
            }

            override fun markActive(leaseId: UUID) {
                events += "routes-active"
            }

            override fun clear(leaseId: UUID) {
                events += "routes-clear"
            }
        }

    private fun shutdownWarpJournal(events: MutableList<String>): WindowsWarpTunnelJournal =
        object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
                events += "warp-persist"
            }

            override fun markWarpActive(leaseId: UUID) {
                events += "warp-active"
            }

            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }

            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
}
