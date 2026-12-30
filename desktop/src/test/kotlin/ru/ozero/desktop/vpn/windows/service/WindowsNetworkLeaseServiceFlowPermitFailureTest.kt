package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import java.util.UUID

class WindowsNetworkLeaseServiceFlowPermitFailureTest {
    @Test
    fun `failed permit does not reserve flow ID and retry installs one exact owned flow`() {
        val events = mutableListOf<String>()
        var permitAttempts = 0
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val warpJournal = permitFailureWarpJournal(events)
        val backend = permitFailureBackend(events)
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("egress WARP owns no route lease")
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = error("no route lease")
                override fun markActive(leaseId: UUID) = error("no route lease")
                override fun clear(leaseId: UUID) = error("no route lease")
            },
            flowBackend = WindowsWarpFlowLeaseBackend {
                permitAttempts++
                events += "permit-$permitAttempts:${it.remoteAddress}"
                if (permitAttempts == 1) error("transient WFP add failure")
                AutoCloseable { events += "flow-close" }
            },
            warpJournal = warpJournal,
            warpBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        val tunnelName = service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        val flowId = UUID.randomUUID()
        val flow = WindowsEgressGuard.WarpTelegramFlow(
            interfaceName = tunnelName,
            interfaceIndex = 12,
            localAddress = "10.64.0.2",
            localPort = 50_123,
            remoteAddress = "149.154.175.50",
        )

        listOf(
            flow.copy(interfaceIndex = 0),
            flow.copy(localPort = 0),
            flow.copy(localPort = 65_536),
            flow.copy(localAddress = "::1"),
            flow.copy(remoteAddress = "::1"),
            flow.copy(remoteAddress = "149.154.175.51"),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                permitFlow(service, caller, leaseId, flowId, invalid)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            permitFlow(service, caller.copy(processId = 45), leaseId, flowId, flow)
        }
        assertThrows(IllegalArgumentException::class.java) {
            permitFlow(service, caller, UUID.randomUUID(), flowId, flow)
        }
        assertEquals(0, permitAttempts)

        assertThrows(IllegalStateException::class.java) {
            permitFlow(service, caller, leaseId, flowId, flow)
        }
        permitFlow(service, caller, leaseId, flowId, flow)
        assertThrows(IllegalArgumentException::class.java) {
            permitFlow(service, caller, leaseId, flowId, flow)
        }

        service.stop(caller, leaseId)

        assertThrows(IllegalStateException::class.java) {
            permitFlow(service, caller, leaseId, flowId, flow)
        }
        assertEquals(2, permitAttempts)
        assertEquals(
            listOf(
                "warp-pending", "warp-active", "permit-1:149.154.175.50", "permit-2:149.154.175.50",
                "flow-close", "tunnel-close", "warp-clear",
            ),
            events,
        )
    }

    private fun permitFlow(
        service: WindowsNetworkLeaseService,
        caller: WindowsPipeCaller,
        leaseId: UUID,
        flowId: UUID,
        flow: WindowsEgressGuard.WarpTelegramFlow,
    ) = service.permitWarpFlow(
        caller,
        leaseId,
        flowId,
        flow.interfaceName,
        flow.interfaceIndex,
        flow.localAddress,
        flow.localPort,
        flow.remoteAddress,
    )

    private fun permitFailureWarpJournal(events: MutableList<String>): WindowsWarpTunnelJournal =
        object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
                events += "warp-pending"
            }
            override fun markWarpActive(leaseId: UUID) {
                events += "warp-active"
            }
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }

    private fun permitFailureBackend(events: MutableList<String>): WindowsWarpTunnelBackend =
        object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) = RoutePlan(
                interfaceName = tunnelName,
                fwmark = null,
                tunnelRoutes = emptyList(),
                bypassRoutes = listOf("198.51.100.8/32"),
                egressOnly = true,
                warpTelegramRoutes = listOf(WarpTelegramRoute(tunnelName, "149.154.175.50/32")),
            )
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "tunnel-close" }
            override fun recover(tunnelName: String) = Unit
        }
}
