package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

class WindowsNetworkLeaseServiceFlowReleaseTest {
    private val caller = WindowsPipeCaller("S-1-5-21-71-72-73-1001", 2, 901, local = true)

    @Test
    fun `flow release enforces lease ownership and retains a failed close for retry`() {
        val events = mutableListOf<String>()
        var closeAttempts = 0
        val fixture = Fixture(events) { _ ->
            AutoCloseable {
                closeAttempts++
                events += "flow-close-$closeAttempts"
                if (closeAttempts == 1) error("transient flow release failure")
            }
        }
        val leaseId = UUID.randomUUID()
        val tunnelName = fixture.service.startWarp(caller, leaseId, "synthetic profile", false, true)
        val flowId = UUID.randomUUID()
        fixture.service.permitWarpFlow(
            caller,
            leaseId,
            flowId,
            tunnelName,
            interfaceIndex = 12,
            localAddress = "10.64.0.2",
            localPort = 50_123,
            remoteAddress = "149.154.175.50",
        )

        assertThrows(IllegalArgumentException::class.java) {
            fixture.service.releaseWarpFlow(caller.copy(processId = caller.processId + 1), leaseId, flowId)
        }
        assertThrows(IllegalArgumentException::class.java) {
            fixture.service.releaseWarpFlow(caller, UUID.randomUUID(), flowId)
        }
        fixture.service.releaseWarpFlow(caller, leaseId, UUID.randomUUID())
        assertEquals(0, closeAttempts)

        assertThrows(IllegalStateException::class.java) {
            fixture.service.releaseWarpFlow(caller, leaseId, flowId)
        }
        fixture.service.releaseWarpFlow(caller, leaseId, flowId)
        fixture.service.releaseWarpFlow(caller, leaseId, flowId)
        assertEquals(2, closeAttempts)

        fixture.service.stop(caller, leaseId)
        assertEquals(
            listOf(
                "warp-pending", "tunnel-install", "warp-active", "flow-permit",
                "flow-close-1", "flow-close-2", "tunnel-close", "warp-clear",
            ),
            events,
        )
    }

    @Test
    fun `flow release after its parent lease stops is idempotent`() {
        val events = mutableListOf<String>()
        var flowCloses = 0
        val fixture = Fixture(events) {
            AutoCloseable {
                flowCloses++
                events += "flow-close"
            }
        }
        val leaseId = UUID.randomUUID()
        val tunnelName = fixture.service.startWarp(caller, leaseId, "synthetic profile", false, true)
        val flowId = UUID.randomUUID()
        fixture.service.permitWarpFlow(
            caller,
            leaseId,
            flowId,
            tunnelName,
            interfaceIndex = 12,
            localAddress = "10.64.0.2",
            localPort = 50_124,
            remoteAddress = "149.154.175.50",
        )

        fixture.service.stop(caller, leaseId)
        fixture.service.releaseWarpFlow(caller, leaseId, flowId)

        assertEquals(1, flowCloses)
        assertEquals("warp-clear", events.last())
    }

    private class Fixture(
        private val events: MutableList<String>,
        flowPermit: (WindowsEgressGuard.WarpTelegramFlow) -> AutoCloseable,
    ) {
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("egress-only WARP has no route lease")
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit

                override fun markActive(leaseId: UUID) = Unit

                override fun clear(leaseId: UUID) = Unit
            },
            flowBackend = WindowsWarpFlowLeaseBackend { flow ->
                events += "flow-permit"
                flowPermit(flow)
            },
            warpJournal = object : WindowsWarpTunnelJournal {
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
            },
            warpBackend = object : WindowsWarpTunnelBackend {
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
                    egressOnly = egressOnly,
                    warpTelegramRoutes = listOf(
                        WarpTelegramRoute(tunnelName, "149.154.175.50/32"),
                    ),
                )

                override fun install(configIni: String, tunnelName: String) = AutoCloseable {
                    events += "tunnel-close"
                }.also { events += "tunnel-install" }

                override fun recover(tunnelName: String) = Unit
            },
        )
    }
}
