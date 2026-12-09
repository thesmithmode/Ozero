package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100-200-300-1001", sessionId = 1, processId = 44, local = true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    @Test
    fun `WARP egress tunnel stays under one lease until policy routes attach`() {
        val events = mutableListOf<String>()
        val networkJournal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "route-persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "route-active"
            }
            override fun clear(leaseId: UUID) {
                events += "route-clear"
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
                events +=
                    "warp-persist:$tunnelName"
            }
            override fun markWarpActive(leaseId: UUID) {
                events += "warp-active"
            }
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        var generatedName = ""
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan {
                assertEquals("sensitive-test-key", configIni)
                generatedName = tunnelName
                return plan.copy(interfaceName = tunnelName, tunnelRoutes = emptyList(), egressOnly = true)
            }
            override fun install(configIni: String, tunnelName: String): AutoCloseable {
                events += "warp-install"
                return AutoCloseable { events += "warp-stop" }
            }
            override fun recover(tunnelName: String) {
                events += "warp-recover"
            }
        }
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                assertEquals(generatedName, plan.interfaceName)
                events += "route-activate"
                return AutoCloseable { events += "route-stop" }
            }
        }
        val service =
            WindowsNetworkLeaseService(configurator, networkJournal, warpJournal = warpJournal, warpBackend = backend)
        val leaseId = UUID.randomUUID()

        val tunnelName = service.startWarp(caller, leaseId, "sensitive-test-key", bypassLan = false, egressOnly = true)
        assertEquals(generatedName, tunnelName)
        service.stop(caller, leaseId)

        assertEquals(
            listOf("warp-persist:$tunnelName", "warp-install", "warp-active", "warp-stop", "warp-clear"),
            events,
        )
    }

    @Test
    fun `route-only broker start cannot claim WARP Telegram route ownership`() {
        val events = mutableListOf<String>()
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error(
                    "route-only WARP bypass must not mutate routes",
                )
            },
            journal = journal,
        )
        val warpPlan = plan.copy(
            interfaceName = "ozero-fptn",
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute("ozero-fptn", "149.154.175.50/32"),
            ),
        )

        assertThrows(IllegalArgumentException::class.java) {
            service.start(caller, UUID.randomUUID(), warpPlan)
        }
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `WARP policy attachment is bound to generated tunnel identity and shares one lease`() {
        val events = mutableListOf<String>()
        var generatedTunnel = ""
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist:$leaseId"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }

            override fun clear(leaseId: UUID) {
                events += "clear:$leaseId"
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) { }
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) = plan.copy(interfaceName = tunnelName, tunnelRoutes = emptyList(), egressOnly = egressOnly)
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-stop" }
            override fun recover(tunnelName: String) = Unit
        }
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                assertEquals(generatedTunnel, plan.warpTelegramRoutes.single().interfaceName)
                events += "route-start"
                return AutoCloseable { events += "route-stop" }
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator,
            journal,
            WindowsWarpFlowLeaseBackend {
                events += "flow-start"
                AutoCloseable { events += "flow-stop" }
            },
            warpJournal = warpJournal,
            warpBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        generatedTunnel = service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        val attachmentId = UUID.randomUUID()
        val policyPlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute(generatedTunnel, "149.154.175.50/32"),
            ),
        )
        assertTrue(generatedTunnel != policyPlan.interfaceName)
        assertThrows(IllegalArgumentException::class.java) {
            service.attachWarpPolicy(
                caller,
                leaseId,
                UUID.randomUUID(),
                policyPlan.copy(
                    warpTelegramRoutes = listOf(
                        ru.ozero.desktop.vpn.routing.WarpTelegramRoute(
                            "ozeroSpoofed",
                            "149.154.175.50/32",
                        ),
                    ),
                ),
            )
        }
        service.attachWarpPolicy(caller, leaseId, attachmentId, policyPlan)
        assertThrows(IllegalStateException::class.java) {
            service.start(caller, UUID.randomUUID(), plan)
        }
        service.permitWarpFlow(
            caller,
            leaseId,
            UUID.randomUUID(),
            generatedTunnel,
            17,
            "10.20.30.40",
            50123,
            "149.154.175.50",
        )
        service.stop(caller, leaseId)

        assertEquals(
            listOf(
                "persist:$attachmentId",
                "route-start",
                "active",
                "flow-start",
                "flow-stop",
                "warp-stop",
                "route-stop",
                "clear:$attachmentId",
                "warp-clear",
            ),
            events,
        )
    }

    @Test
    fun `failed policy activation retains journal cleanup state until retry`() {
        val events = mutableListOf<String>()
        var clearAttempts = 0
        var persistAttempts = 0
        var flowAttempts = 0
        var generatedTunnel = ""
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                persistAttempts++
                events += "persist:$leaseId"
            }
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                clearAttempts++
                events += "clear:$leaseId:$clearAttempts"
                if (clearAttempts == 1) error("transient journal clear failure")
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan {
                generatedTunnel = tunnelName
                return plan.copy(interfaceName = tunnelName, tunnelRoutes = emptyList(), egressOnly = true)
            }
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-stop" }
            override fun recover(tunnelName: String) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable =
                    throw RouteConfigurationException("policy route activation failed after rollback")
            },
            journal = journal,
            flowBackend = WindowsWarpFlowLeaseBackend {
                flowAttempts++
                AutoCloseable { }
            },
            warpJournal = warpJournal,
            warpBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        val attachmentId = UUID.randomUUID()
        val policyPlan = plan.copy(
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute(generatedTunnel, "149.154.175.50/32"),
            ),
        )

        assertThrows(RouteConfigurationException::class.java) {
            service.attachWarpPolicy(caller, leaseId, attachmentId, policyPlan)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.attachWarpPolicy(caller, leaseId, UUID.randomUUID(), policyPlan)
        }
        assertEquals(1, persistAttempts)
        assertThrows(IllegalStateException::class.java) {
            service.permitWarpFlow(
                caller, leaseId, UUID.randomUUID(), generatedTunnel, 17, "10.20.30.40", 50123, "149.154.175.50",
            )
        }
        assertEquals(0, flowAttempts)

        service.stop(caller, leaseId)

        assertEquals(2, clearAttempts)
        assertEquals("warp-clear", events.last())
    }

    @Test
    fun `failed policy journal clear after detach blocks flows and retries without reclosing routes`() {
        val fixture = policyCleanupFixture()

        assertThrows(IllegalStateException::class.java) {
            fixture.service.detachWarpPolicy(caller, fixture.leaseId, fixture.attachmentId)
        }
        assertThrows(IllegalStateException::class.java) { fixture.permitFlow() }
        assertEquals(0, fixture.flowAttempts())

        fixture.service.detachWarpPolicy(caller, fixture.leaseId, fixture.attachmentId)
        fixture.service.stop(caller, fixture.leaseId)

        assertEquals(1, fixture.routeCloseAttempts())
        assertEquals(2, fixture.clearAttempts())
    }

    @Test
    fun `failed policy journal clear during stop blocks flows and retries without reclosing routes`() {
        val fixture = policyCleanupFixture()

        assertThrows(IllegalStateException::class.java) { fixture.service.stop(caller, fixture.leaseId) }
        assertThrows(IllegalStateException::class.java) { fixture.permitFlow() }
        assertEquals(0, fixture.flowAttempts())

        fixture.service.stop(caller, fixture.leaseId)

        assertEquals(1, fixture.routeCloseAttempts())
        assertEquals(2, fixture.clearAttempts())
    }

    private data class PolicyCleanupFixture(
        val service: WindowsNetworkLeaseService,
        val leaseId: UUID,
        val attachmentId: UUID,
        private val closeAttempts: () -> Int,
        private val journalClearAttempts: () -> Int,
        private val flowPermitAttempts: () -> Int,
        private val tryPermit: () -> Unit,
    ) {
        fun routeCloseAttempts() = closeAttempts()
        fun clearAttempts() = journalClearAttempts()
        fun flowAttempts() = flowPermitAttempts()
        fun permitFlow() = tryPermit()
    }

    private fun policyCleanupFixture(): PolicyCleanupFixture {
        val events = mutableListOf<String>()
        var generatedTunnel = ""
        var routeCloseAttempts = 0
        var journalClearAttempts = 0
        var flowPermitAttempts = 0
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                journalClearAttempts++
                if (journalClearAttempts == 1) error("transient journal clear failure")
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) = Unit
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        val warpBackend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan {
                generatedTunnel = tunnelName
                return plan.copy(
                    interfaceName = tunnelName,
                    tunnelRoutes = emptyList(),
                    warpTelegramRoutes = emptyList(),
                    egressOnly = true,
                )
            }
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-close" }
            override fun recover(tunnelName: String) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable { routeCloseAttempts++ }
            },
            journal = journal,
            flowBackend = WindowsWarpFlowLeaseBackend {
                flowPermitAttempts++
                AutoCloseable { }
            },
            warpJournal = warpJournal,
            warpBackend = warpBackend,
        )
        val leaseId = UUID.randomUUID()
        val attachmentId = UUID.randomUUID()
        service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        service.attachWarpPolicy(
            caller,
            leaseId,
            attachmentId,
            plan.copy(
                warpTelegramRoutes = listOf(
                    ru.ozero.desktop.vpn.routing.WarpTelegramRoute(generatedTunnel, "149.154.175.50/32"),
                ),
            ),
        )
        return PolicyCleanupFixture(
            service,
            leaseId,
            attachmentId,
            { routeCloseAttempts },
            { journalClearAttempts },
            { flowPermitAttempts },
        ) {
            service.permitWarpFlow(
                caller,
                leaseId,
                UUID.randomUUID(),
                generatedTunnel,
                17,
                "10.20.30.40",
                50_123,
                "149.154.175.50",
            )
        }
    }

    @Test
    fun `WARP cleanup failure retains the owned lease for retry and rejects another caller`() {
        val events = mutableListOf<String>()
        val networkJournal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                events += "route-clear"
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        var closes = 0
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) =
                plan.copy(
                    interfaceName = tunnelName,
                    tunnelRoutes = if (egressOnly) emptyList() else plan.tunnelRoutes,
                    egressOnly = egressOnly,
                )
            override fun install(configIni: String, tunnelName: String) = AutoCloseable {
                closes++
                events += "tunnel-stop-$closes"
                if (closes == 1) error("tunnel cleanup failed")
            }
            override fun recover(tunnelName: String) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable { events += "route-stop" }
            },
            journal = networkJournal,
            warpJournal = warpJournal,
            warpBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = false)

        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(processId = 45), leaseId)
        }
        assertThrows(IllegalStateException::class.java) { service.stop(caller, leaseId) }
        assertEquals(listOf("tunnel-stop-1"), events)
        service.stop(caller, leaseId)
        assertEquals(2, closes)
        assertEquals(listOf("tunnel-stop-1", "tunnel-stop-2", "route-stop", "route-clear", "warp-clear"), events)
    }

    @Test
    fun `failed WARP install retains write-ahead identity until service cleanup retry succeeds`() {
        val events = mutableListOf<String>()
        val networkJournal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
                events +=
                    "persist:$tunnelName"
            }
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) {
                events += "clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        var recoveryAttempts = 0
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) =
                plan.copy(
                    interfaceName = tunnelName,
                    tunnelRoutes = if (egressOnly) emptyList() else plan.tunnelRoutes,
                    egressOnly = egressOnly,
                )
            override fun install(configIni: String, tunnelName: String): AutoCloseable = error(
                "install command failed after service registration",
            )
            override fun recover(tunnelName: String) {
                recoveryAttempts++
                events += "recover:$tunnelName"
                if (recoveryAttempts == 1) error("SCM unregister failed")
                events += "removed"
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error(
                    "routing must not start after tunnel install failure",
                )
            },
            journal = networkJournal,
            warpJournal = warpJournal,
            warpBackend = backend,
        )

        assertThrows(IllegalStateException::class.java) {
            service.startWarp(caller, UUID.randomUUID(), "profile", bypassLan = false, egressOnly = false)
        }
        service.retryDisconnectedOwnerCleanup()

        assertEquals(2, recoveryAttempts)
        assertEquals(1, events.count { it == "removed" })
        assertEquals("clear", events.last())
    }

    @Test
    fun `service restart stops journaled tunnel while persistent route guard recovery remains pending`() {
        val events = mutableListOf<String>()
        val journal = object : WindowsRecoverableNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
            override fun clearRecovered() {
                events += "clear-recovered-routes"
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { }
            },
            journal = journal,
        )

        service.recoverBeforeAcceptingClients(
            recoverHevProcesses = { events += "recover-hev-child" },
            recoverWarpTunnel = { events += "recover-tunnel" },
            recoverNetworkState = { events += "recover-network" },
        )

        assertEquals(listOf("recover-hev-child", "recover-tunnel", "recover-network", "clear-recovered-routes"), events)
    }

    @Test
    fun `failed start stops tunnel before closing pending route guard and retries both`() {
        val events = mutableListOf<String>()
        val networkJournal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                events += "route-journal-clear"
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) {
                events += "warp-journal-clear"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        var tunnelCloseAttempts = 0
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) =
                plan.copy(
                    interfaceName = tunnelName,
                    tunnelRoutes = if (egressOnly) emptyList() else plan.tunnelRoutes,
                    egressOnly = egressOnly,
                )
            override fun install(configIni: String, tunnelName: String) = AutoCloseable {
                events += "tunnel-close"
                tunnelCloseAttempts++
                if (tunnelCloseAttempts == 1) error("tunnel uninstall failed")
            }
            override fun recover(tunnelName: String) = Unit
        }
        val pendingRoutes = AutoCloseable { events += "route-guard-close" }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = throw RouteConfigurationException(
                    "route setup failed",
                    pendingCleanup = pendingRoutes,
                )
            },
            journal = networkJournal,
            warpJournal = warpJournal,
            warpBackend = backend,
        )

        assertThrows(RouteConfigurationException::class.java) {
            service.startWarp(caller, UUID.randomUUID(), "profile", bypassLan = false, egressOnly = false)
        }
        assertEquals(listOf("tunnel-close"), events)

        service.retryDisconnectedOwnerCleanup()

        assertEquals(
            listOf("tunnel-close", "tunnel-close", "route-guard-close", "route-journal-clear", "warp-journal-clear"),
            events,
        )
    }

    @Test
    fun `service journals before network changes and retains lease until cleanup`() {
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "activate"
                return AutoCloseable { events += "cleanup" }
            }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()

        service.start(caller, id, plan)
        service.stop(caller, id)

        assertEquals(listOf("persist", "activate", "active", "cleanup", "clear"), events)
    }

    @Test
    fun `HEV broker lease journals starts process activates routes then stops process before routes`() {
        val events = mutableListOf<String>()
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val process = object : WindowsHevServiceProcess {
            override fun isAlive() = true
            override fun awaitExit(timeoutMillis: Long) = false
            override fun exitCodeOrNull(): Int? = null
            override fun close() {
                events += "process-stop"
            }
        }
        val backend = object : WindowsHevTunnelBackend {
            override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess {
                events += "process-start"
                return process
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "routes-start"
                    return AutoCloseable { events += "routes-stop" }
                }
            },
            journal = journal,
            hevBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        val request = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = leaseId,
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = "ozero",
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = "fc00::1",
            udpMode = true,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = plan.copy(interfaceName = "ozero"),
        )

        service.startHev(caller, request)
        service.stop(caller, leaseId)

        assertEquals(
            listOf("journal", "process-start", "routes-start", "active", "process-stop", "routes-stop", "clear"),
            events,
        )
    }

    @Test
    fun `HEV route startup failure keeps route guard until service process cleanup succeeds`() {
        val events = mutableListOf<String>()
        var stopAttempts = 0
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal"
            }
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                events += "journal-clear"
            }
        }
        val backend = WindowsHevTunnelBackend {
            events += "process-start"
            object : WindowsHevServiceProcess {
                override fun isAlive() = true
                override fun awaitExit(timeoutMillis: Long) = false
                override fun exitCodeOrNull(): Int? = null
                override fun close() {
                    stopAttempts++
                    events += "process-stop-$stopAttempts"
                    if (stopAttempts == 1) error("HEV process could not stop")
                }
            }
        }
        val routeGuard = AutoCloseable { events += "route-guard-stop" }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = throw RouteConfigurationException(
                    "route activation failed", pendingCleanup = routeGuard,
                )
            },
            journal = journal,
            hevBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        val request = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = leaseId,
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = "ozero",
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = "fc00::1",
            udpMode = true,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = plan.copy(interfaceName = "ozero"),
        )

        assertThrows(RouteConfigurationException::class.java) { service.startHev(caller, request) }
        assertEquals(listOf("journal", "process-start", "process-stop-1"), events)
        service.stop(caller, leaseId)
        assertEquals(
            listOf("journal", "process-start", "process-stop-1", "process-stop-2", "route-guard-stop", "journal-clear"),
            events,
        )
    }

    @Test
    fun `unexpected HEV native exit records bounded actionable output in service journal`() {
        val diagnostics = mutableListOf<String>()
        val journal = object : WindowsNetworkLeaseJournal, WindowsFailureJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
            override fun recordFailure(category: String, failure: Throwable) {
                diagnostics += "$category:${failure.message}"
            }
        }
        var alive = true
        val backend = WindowsHevTunnelBackend {
            object : WindowsHevServiceProcess {
                override fun isAlive() = alive
                override fun awaitExit(timeoutMillis: Long) = false
                override fun exitCodeOrNull(): Int? = if (alive) null else 23
                override fun diagnosticTail() = "Wintun adapter initialization failed"
                override fun close() {
                    alive = false
                }
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable { }
            },
            journal = journal,
            hevBackend = backend,
        )
        val leaseId = UUID.randomUUID()
        val request = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = leaseId,
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = "ozero",
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = "fc00::1",
            udpMode = true,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = plan.copy(interfaceName = "ozero"),
        )
        service.startHev(caller, request)
        alive = false

        assertEquals(23, service.hevExitCode(caller, leaseId))
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics.single().contains("Wintun adapter initialization failed"))
        assertTrue(diagnostics.single().contains("23"))
    }

    @Test
    fun `failed network cleanup keeps service lease and recovery record`() {
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable =
                AutoCloseable {
                    events += "cleanup"
                    error("WFP rollback failed")
                }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()
        service.start(caller, id, plan)

        assertThrows(IllegalStateException::class.java) { service.stop(caller, id) }
        assertThrows(IllegalStateException::class.java) { service.start(caller, UUID.randomUUID(), plan) }
        assertEquals(listOf("persist", "active", "cleanup"), events)
    }

    @Test
    fun `lease cannot be stopped by another caller or noninteractive session`() {
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()
        service.start(caller, id, plan)

        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(sessionId = 0), id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(processId = 0), id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(userSid = "S-1-5-18"), id)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(caller.copy(processId = 45), id)
        }
        service.stop(caller, id)
    }

    @Test
    fun `pipe disconnect releases only its own active network lease`() {
        var cleanupCount = 0
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { cleanupCount++ }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val id = UUID.randomUUID()
        service.start(caller, id, plan)
        service.releaseAfterPipeDisconnect(caller.copy(processId = caller.processId + 1))
        assertEquals(0, cleanupCount)
        service.releaseAfterPipeDisconnect(caller)
        assertEquals(1, cleanupCount)
    }

    @Test
    fun `failed disconnect cleanup blocks new owners until service retry succeeds`() {
        var cleanupAttempts = 0
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {
                cleanupAttempts++
                if (cleanupAttempts == 1) error("transient route cleanup failure")
            }
        }
        var journalClears = 0
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) {
                journalClears++
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val originalId = UUID.randomUUID()
        val nextOwner = caller.copy(processId = caller.processId + 1)
        service.start(caller, originalId, plan)

        assertThrows(IllegalStateException::class.java) { service.releaseAfterPipeDisconnect(caller) }
        assertThrows(IllegalStateException::class.java) { service.start(nextOwner, UUID.randomUUID(), plan) }
        assertEquals(0, journalClears)

        service.retryDisconnectedOwnerCleanup()

        assertEquals(2, cleanupAttempts)
        assertEquals(1, journalClears)
        service.start(nextOwner, UUID.randomUUID(), plan)
    }

    @Test
    fun `WARP flow permits are service owned and removed before route guard`() {
        val events = mutableListOf<String>()
        val policyPlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
            warpTelegramRoutes = listOf(
                ru.ozero.desktop.vpn.routing.WarpTelegramRoute("ozero-warp", "149.154.175.50/32"),
            ),
        )
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "route-persist"
            }

            override fun markActive(leaseId: UUID) {
                events += "route-active"
            }

            override fun clear(leaseId: UUID) {
                events += "route-clear"
            }
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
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
        var generatedTunnel = ""
        val warpBackend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ): RoutePlan {
                generatedTunnel = tunnelName
                return policyPlan.copy(
                    interfaceName = tunnelName,
                    tunnelRoutes = if (egressOnly) emptyList() else policyPlan.tunnelRoutes,
                    warpTelegramRoutes = emptyList(),
                    egressOnly = egressOnly,
                )
            }
            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-close" }
            override fun recover(tunnelName: String) = Unit
        }
        val backend = WindowsWarpFlowLeaseBackend { flow ->
            assertEquals("149.154.175.50", flow.remoteAddress)
            assertEquals(443, flow.remotePort)
            events += "permit"
            AutoCloseable { events += "flow-close" }
        }
        val service = WindowsNetworkLeaseService(
            object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "route-activate"
                    return AutoCloseable { events += "route-close" }
                }
            },
            journal,
            backend,
            warpJournal = warpJournal,
            warpBackend = warpBackend,
        )
        val leaseId = UUID.randomUUID()
        val flowId = UUID.randomUUID()
        service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = true)
        service.attachWarpPolicy(
            caller,
            leaseId,
            UUID.randomUUID(),
            policyPlan.copy(
                warpTelegramRoutes = policyPlan.warpTelegramRoutes.map { it.copy(interfaceName = generatedTunnel) },
            ),
        )
        service.permitWarpFlow(
            caller,
            leaseId,
            flowId,
            generatedTunnel,
            12,
            "10.20.30.40",
            50_123,
            "149.154.175.50",
        )
        assertThrows(IllegalArgumentException::class.java) {
            service.permitWarpFlow(
                caller,
                leaseId,
                UUID.randomUUID(),
                "other",
                12,
                "10.20.30.40",
                50_124,
                "149.154.175.50",
            )
        }
        service.stop(caller, leaseId)

        assertEquals(
            listOf(
                "warp-persist", "warp-active", "route-persist", "route-activate", "route-active",
                "permit", "flow-close", "warp-close", "route-close", "route-clear", "warp-clear",
            ),
            events,
        )
    }

    @Test
    fun `Windows IPv4-only WARP plan permits only an allowlisted SOCKS flow through the service`() {
        val config = when (
            val parsed = DesktopWarpProfile.parse(
                """
                [Interface]
                PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                Address = 10.64.0.2/32
                DNS = 1.1.1.1

                [Peer]
                PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
                AllowedIPs = 0.0.0.0/0
                Endpoint = 198.51.100.1:2408
                """.trimIndent(),
            )
        ) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile.config
            else -> error("Test WARP profile must parse")
        }
        val plan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable { events += "route-close" }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val warpJournal = object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = Unit
            override fun markWarpActive(leaseId: UUID) = Unit
            override fun clearWarp(leaseId: UUID) = Unit
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }
        val warpBackend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) = plan.copy(
                interfaceName = tunnelName,
                warpTelegramRoutes = plan.warpTelegramRoutes.map { it.copy(interfaceName = tunnelName) },
                egressOnly = egressOnly,
            )

            override fun install(configIni: String, tunnelName: String) = AutoCloseable { events += "warp-close" }
            override fun recover(tunnelName: String) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator,
            journal,
            WindowsWarpFlowLeaseBackend { flow ->
                events += "permit:${flow.remoteAddress}"
                AutoCloseable { events += "flow-close" }
            },
            warpJournal = warpJournal,
            warpBackend = warpBackend,
        )
        val leaseId = UUID.randomUUID()

        val tunnelName = service.startWarp(
            caller,
            leaseId,
            ru.ozero.enginewarp.WarpIniBuilder.build(config),
            bypassLan = false,
            egressOnly = false,
        )
        service.permitWarpFlow(
            caller,
            leaseId,
            UUID.randomUUID(),
            tunnelName,
            12,
            "10.64.0.2",
            50_123,
            "149.154.175.50",
        )
        assertThrows(IllegalArgumentException::class.java) {
            service.permitWarpFlow(
                caller,
                leaseId,
                UUID.randomUUID(),
                plan.interfaceName,
                12,
                "10.64.0.2",
                50_124,
                "198.51.100.2",
            )
        }
        service.stop(caller, leaseId)

        assertEquals(listOf("permit:149.154.175.50", "flow-close", "warp-close", "route-close"), events)
    }

    @Test
    fun `failed activation leaves pending journal when cleanup is unconfirmed`() {
        val events = mutableListOf<String>()
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                throw IllegalStateException("activation failed")
            }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        assertThrows(IllegalStateException::class.java) { service.start(caller, UUID.randomUUID(), plan) }
        assertEquals(listOf("persist"), events)
    }

    @Test
    fun `route lease stop is idempotent after resource and journal cleanup`() {
        val events = mutableListOf<String>()
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "activate"
                    return AutoCloseable { events += "close" }
                }
            },
            journal = journal,
        )
        val leaseId = UUID.randomUUID()
        service.start(caller, leaseId, plan)

        service.stop(caller, leaseId)
        service.stop(caller, leaseId)

        assertEquals(listOf("persist", "activate", "active", "close", "clear"), events)
    }

    @Test
    fun `failed active journal update retains route cleanup for a later stop retry`() {
        val events = mutableListOf<String>()
        var closeAttempts = 0
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active-failed"
                error("active journal update failed")
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "activate"
                    return AutoCloseable {
                        closeAttempts++
                        events += "close-$closeAttempts"
                        if (closeAttempts == 1) error("transient route cleanup failure")
                    }
                }
            },
            journal = journal,
        )
        val leaseId = UUID.randomUUID()

        assertThrows(IllegalStateException::class.java) { service.start(caller, leaseId, plan) }
        assertEquals(listOf("persist", "activate", "active-failed", "close-1"), events)
        service.stop(caller, leaseId)

        assertEquals(
            listOf("persist", "activate", "active-failed", "close-1", "close-2", "clear"),
            events,
        )
    }

    @Test
    fun `startup recovery retries failed network restoration before clearing journal`() {
        val events = mutableListOf<String>()
        var failNetworkRecovery = true
        val journal = object : WindowsRecoverableNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
            override fun clearRecovered() {
                events += "clear-recovered"
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("not used")
            },
            journal = journal,
        )
        val recoverHev = { events += "hev" }
        val recoverWarp = { events += "warp" }
        val recoverNetwork = {
            events += "network"
            if (failNetworkRecovery) {
                failNetworkRecovery = false
                error("network recovery failed")
            }
        }

        assertThrows(IllegalStateException::class.java) {
            service.recoverBeforeAcceptingClients(recoverHev, recoverWarp, recoverNetwork)
        }
        assertEquals(listOf("hev", "warp", "network"), events)

        service.recoverBeforeAcceptingClients(recoverHev, recoverWarp, recoverNetwork)

        assertEquals(
            listOf("hev", "warp", "network", "hev", "warp", "network", "clear-recovered"),
            events,
        )
    }
}
