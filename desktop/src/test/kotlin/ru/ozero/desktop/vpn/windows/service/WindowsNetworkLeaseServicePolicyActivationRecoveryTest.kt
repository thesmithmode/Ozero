package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class WindowsNetworkLeaseServicePolicyActivationRecoveryTest {
    @Test
    fun `failed stop rejects new policy and flows while allowing cleanup retries`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val leaseId = UUID.randomUUID()
        var clearAttempts = 0
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable { events += "policy-close" }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
                override fun markActive(leaseId: UUID) = Unit
                override fun clear(leaseId: UUID) = Unit
            },
            flowBackend = WindowsWarpFlowLeaseBackend {
                events += "flow-permit"
                AutoCloseable { events += "flow-close" }
            },
            warpJournal = object : WindowsWarpTunnelJournal {
                override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
                override fun markWarpActive(leaseId: UUID) = Unit
                override fun clearWarp(leaseId: UUID) {
                    clearAttempts++
                    events += "warp-clear-$clearAttempts"
                    if (clearAttempts == 1) throw IOException("journal unavailable")
                }
                override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
            },
            warpBackend = object : WindowsWarpTunnelBackend {
                override fun validateAndBuildPlan(
                    configIni: String,
                    tunnelName: String,
                    bypassLan: Boolean,
                    egressOnly: Boolean,
                ) = warpPlan(tunnelName, egressOnly)

                override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-close" }
                override fun recover(tunnelName: String) = Unit
            },
        )
        val tunnel = service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        val policy = warpPlan(tunnel, egressOnly = false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)

        assertThrows(IOException::class.java) { service.stop(caller, leaseId) }
        val policyFailure = assertThrows(IllegalStateException::class.java) {
            service.attachWarpPolicy(caller, leaseId, UUID.randomUUID(), policy)
        }
        val flowFailure = assertThrows(IllegalStateException::class.java) {
            service.permitFlow(caller, leaseId, tunnel)
        }
        assertEquals("Windows network lease cleanup is pending", policyFailure.message)
        assertEquals("Windows network lease cleanup is pending", flowFailure.message)
        service.releaseWarpFlow(caller, leaseId, UUID.randomUUID())
        service.detachWarpPolicy(caller, leaseId, UUID.randomUUID())
        service.stopForServiceShutdown()
        service.stop(caller, leaseId)

        assertEquals(listOf("warp-close", "warp-clear-1", "warp-clear-2"), events)
    }

    @Test
    fun `service shutdown clears attached policy and tunnel journals in ownership order`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val leaseId = UUID.randomUUID()
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "policy-start"
                    return AutoCloseable { events += "policy-close" }
                }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                    events += "policy-pending"
                }
                override fun markActive(leaseId: UUID) {
                    events += "policy-active"
                }
                override fun clear(leaseId: UUID) {
                    events += "policy-clear"
                }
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
                ) = warpPlan(tunnelName, egressOnly)

                override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-close" }
                override fun recover(tunnelName: String) = Unit
            },
        )

        val tunnel = service.startWarp(caller, leaseId, "synthetic profile", bypassLan = false, egressOnly = true)
        val policy = warpPlan(tunnel, egressOnly = false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        service.attachWarpPolicy(caller, leaseId, UUID.randomUUID(), policy)
        service.stopForServiceShutdown()
        service.stopForServiceShutdown()

        assertEquals(
            listOf(
                "warp-pending", "warp-active", "policy-pending", "policy-start", "policy-active",
                "warp-close", "policy-close", "policy-clear", "warp-clear",
            ),
            events,
        )
    }

    @Test
    fun `policy activation journal failure keeps flows blocked until retained route cleanup completes`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val leaseId = UUID.randomUUID()
        var routeCloseAttempts = 0
        var flowPermits = 0
        val journal = failingPolicyJournal(events)
        val warpJournal = activationWarpJournal(events)
        val warpBackend = activationWarpBackend(events)
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "policy-route-activate"
                    return AutoCloseable {
                        routeCloseAttempts++
                        events += "policy-route-close-$routeCloseAttempts"
                        if (routeCloseAttempts == 1) throw IOException("policy route cleanup is pending")
                    }
                }
            },
            journal = journal,
            flowBackend = WindowsWarpFlowLeaseBackend {
                flowPermits++
                events += "flow-permit"
                AutoCloseable { events += "flow-close" }
            },
            warpJournal = warpJournal,
            warpBackend = warpBackend,
        )
        val tunnelName = service.startWarp(caller, leaseId, "synthetic profile", bypassLan = false, egressOnly = true)
        val attachmentId = UUID.randomUUID()
        val policyPlan = warpPlan(tunnelName, egressOnly = false).copy(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        )

        val failure = assertThrows(IOException::class.java) {
            service.attachWarpPolicy(caller, leaseId, attachmentId, policyPlan)
        }

        assertEquals("policy active state could not be persisted", failure.message)
        assertEquals("policy route cleanup is pending", failure.suppressed.single().message)
        assertThrows(IllegalStateException::class.java) { service.permitFlow(caller, leaseId, tunnelName) }
        assertEquals(0, flowPermits)
        assertEquals(
            listOf(
                "warp-pending", "warp-active", "policy-pending", "policy-route-activate", "policy-active",
                "policy-route-close-1",
            ),
            events,
        )

        service.detachWarpPolicy(caller, leaseId, attachmentId)
        service.permitFlow(caller, leaseId, tunnelName)
        service.stop(caller, leaseId)

        assertEquals(
            listOf(
                "warp-pending", "warp-active", "policy-pending", "policy-route-activate", "policy-active",
                "policy-route-close-1", "policy-route-close-2", "policy-clear", "flow-permit", "flow-close",
                "warp-close", "warp-clear",
            ),
            events,
        )
        assertEquals(2, routeCloseAttempts)
        assertEquals(1, flowPermits)
    }

    @Test
    fun `retry clears policy journal without closing an already released route again`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val leaseId = UUID.randomUUID()
        var clearAttempts = 0
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable { events += "policy-close" }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
                override fun markActive(leaseId: UUID): Unit = throw IOException("active write failed")
                override fun clear(leaseId: UUID) {
                    clearAttempts++
                    events += "policy-clear-$clearAttempts"
                    if (clearAttempts == 1) throw IOException("clear failed")
                }
            },
            warpJournal = object : WindowsWarpTunnelJournal {
                override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
                override fun markWarpActive(leaseId: UUID) = Unit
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
                ) = warpPlan(tunnelName, egressOnly)

                override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-close" }
                override fun recover(tunnelName: String) = Unit
            },
        )
        val tunnel = service.startWarp(caller, leaseId, "synthetic profile", bypassLan = false, egressOnly = true)
        val policy = warpPlan(tunnel, egressOnly = false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        val attachmentId = UUID.randomUUID()

        val failure = assertThrows(IOException::class.java) {
            service.attachWarpPolicy(caller, leaseId, attachmentId, policy)
        }
        assertEquals("active write failed", failure.message)
        assertEquals("clear failed", failure.suppressed.single().message)
        service.detachWarpPolicy(caller, leaseId, attachmentId)
        service.stop(caller, leaseId)

        assertEquals(
            listOf("policy-close", "policy-clear-1", "policy-clear-2", "warp-close", "warp-clear"),
            events,
        )
    }

    private fun WindowsNetworkLeaseService.permitFlow(caller: WindowsPipeCaller, leaseId: UUID, interfaceName: String) {
        permitWarpFlow(
            caller = caller,
            leaseId = leaseId,
            flowId = UUID.randomUUID(),
            interfaceName = interfaceName,
            interfaceIndex = 12,
            localAddress = "10.64.0.2",
            localPort = 50_123,
            remoteAddress = "149.154.175.50",
        )
    }

    private fun warpPlan(tunnelName: String, egressOnly: Boolean) = RoutePlan(
        interfaceName = tunnelName,
        fwmark = null,
        tunnelRoutes = if (egressOnly) emptyList() else listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
        egressOnly = egressOnly,
        warpTelegramRoutes = listOf(WarpTelegramRoute(tunnelName, "149.154.175.50/32")),
    )

    private fun failingPolicyJournal(events: MutableList<String>): WindowsNetworkLeaseJournal =
        object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "policy-pending"
            }
            override fun markActive(leaseId: UUID) {
                events += "policy-active"
                throw IOException("policy active state could not be persisted")
            }
            override fun clear(leaseId: UUID) {
                events += "policy-clear"
            }
        }

    private fun activationWarpJournal(events: MutableList<String>): WindowsWarpTunnelJournal =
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

    private fun activationWarpBackend(events: MutableList<String>): WindowsWarpTunnelBackend =
        object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan {
                return warpPlan(tunnelName, egressOnly)
            }

            override fun install(configIni: String, tunnelName: String) = AutoCloseable {
                events += "warp-close"
            }

            override fun recover(tunnelName: String) = Unit
        }
}
