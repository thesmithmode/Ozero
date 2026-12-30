package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceRecoveryTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100-200-300-1001", sessionId = 1, processId = 44, local = true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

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
    fun `retry after journal clear failure does not close an already released route`() {
        val events = mutableListOf<String>()
        var clearAttempts = 0
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable {
                    check("close" !in events) { "route closed twice" }
                    events += "close"
                }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
                override fun markActive(leaseId: UUID) = Unit
                override fun clear(leaseId: UUID) {
                    clearAttempts++
                    events += "clear-$clearAttempts"
                    if (clearAttempts == 1) error("journal unavailable")
                }
            },
        )
        val leaseId = UUID.randomUUID()
        service.start(caller, leaseId, plan)

        assertThrows(IllegalStateException::class.java) { service.stop(caller, leaseId) }
        service.stopForServiceShutdown()
        service.stop(caller, leaseId)
        assertEquals(listOf("close", "clear-1", "clear-2"), events)
    }

    @Test
    fun `WARP cleanup resumes at failed route without removing tunnel twice`() {
        val events = mutableListOf<String>()
        var routeCloseAttempts = 0
        var clearAttempts = 0
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan) = AutoCloseable {
                    routeCloseAttempts++
                    events += "route-close-$routeCloseAttempts"
                    if (routeCloseAttempts == 1) error("route cleanup pending")
                }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
                override fun markActive(leaseId: UUID) = Unit
                override fun clear(leaseId: UUID) {
                    clearAttempts++
                    events += "route-clear-$clearAttempts"
                    if (clearAttempts == 1) error("journal unavailable")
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
                ) = plan.copy(interfaceName = tunnelName, bypassLan = bypassLan, egressOnly = egressOnly)

                override fun install(configIni: String, tunnelName: String) = AutoCloseable {
                    check("warp-close" !in events) { "tunnel closed twice" }
                    events += "warp-close"
                }
                override fun recover(tunnelName: String) = Unit
            },
        )
        val leaseId = UUID.randomUUID()
        service.startWarp(caller, leaseId, "profile", bypassLan = false, egressOnly = false)

        assertThrows(IllegalStateException::class.java) { service.stop(caller, leaseId) }
        assertThrows(IllegalStateException::class.java) { service.stopForServiceShutdown() }
        service.stop(caller, leaseId)
        assertEquals(
            listOf("warp-close", "route-close-1", "route-close-2", "route-clear-1", "route-clear-2", "warp-clear"),
            events,
        )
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

    @Test
    fun `WARP route rollback retains its tunnel owner until retry then permits a new lease`() {
        val events = mutableListOf<String>()
        var tunnelInstalls = 0
        var tunnelCloses = 0
        var routeAttempts = 0
        val networkJournal = rollbackNetworkJournal(events)
        val warpJournal = rollbackWarpJournal(events)
        val backend = object : WindowsWarpTunnelBackend {
            override fun validateAndBuildPlan(
                configIni: String,
                tunnelName: String,
                bypassLan: Boolean,
                egressOnly: Boolean,
            ) = plan.copy(interfaceName = tunnelName, egressOnly = egressOnly)

            override fun install(configIni: String, tunnelName: String): AutoCloseable {
                tunnelInstalls++
                events += "tunnel-install:$tunnelInstalls"
                return AutoCloseable {
                    tunnelCloses++
                    events += "tunnel-close:$tunnelCloses"
                    if (tunnelCloses == 1) error("tunnel removal has not completed")
                }
            }

            override fun recover(tunnelName: String) = Unit
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    routeAttempts++
                    if (routeAttempts == 1) {
                        throw RouteConfigurationException(
                            "route setup failed after tunnel installation",
                            pendingCleanup = AutoCloseable { events += "route-close-pending" },
                        )
                    }
                    events += "route-install"
                    return AutoCloseable { events += "route-close" }
                }
            },
            journal = networkJournal,
            warpJournal = warpJournal,
            warpBackend = backend,
        )
        val initialLeaseId = UUID.randomUUID()
        val otherCaller = caller.copy(processId = caller.processId + 1)

        assertThrows(RouteConfigurationException::class.java) {
            service.startWarp(caller, initialLeaseId, "profile", bypassLan = false, egressOnly = false)
        }
        assertInitialRollbackEvents(events, initialLeaseId)
        assertThrows(IllegalStateException::class.java) {
            service.startWarp(otherCaller, UUID.randomUUID(), "profile", bypassLan = false, egressOnly = false)
        }

        service.retryDisconnectedOwnerCleanup()

        assertRetriedRollbackEvents(events, initialLeaseId)
        val nextLeaseId = UUID.randomUUID()
        service.startWarp(caller, nextLeaseId, "profile", bypassLan = false, egressOnly = false)
        assertThrows(IllegalArgumentException::class.java) {
            service.stop(otherCaller, nextLeaseId)
        }
        service.stop(caller, nextLeaseId)

        assertRollbackAndNextLeaseEvents(events, initialLeaseId, nextLeaseId)
    }

    private fun rollbackNetworkJournal(events: MutableList<String>): WindowsNetworkLeaseJournal =
        object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "route-persist:$leaseId"
            }
            override fun markActive(leaseId: UUID) {
                events += "route-active:$leaseId"
            }
            override fun clear(leaseId: UUID) {
                events += "route-clear:$leaseId"
            }
        }

    private fun rollbackWarpJournal(events: MutableList<String>): WindowsWarpTunnelJournal =
        object : WindowsWarpTunnelJournal {
            override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) {
                events += "warp-persist:$leaseId"
            }
            override fun markWarpActive(leaseId: UUID) {
                events += "warp-active:$leaseId"
            }
            override fun clearWarp(leaseId: UUID) {
                events += "warp-clear:$leaseId"
            }
            override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = Unit
        }

    private fun assertRollbackAndNextLeaseEvents(events: List<String>, initialLeaseId: UUID, nextLeaseId: UUID) {
        assertEquals(
            listOf(
                "warp-persist:$initialLeaseId",
                "tunnel-install:1",
                "route-persist:$initialLeaseId",
                "tunnel-close:1",
                "tunnel-close:2",
                "route-close-pending",
                "route-clear:$initialLeaseId",
                "warp-clear:$initialLeaseId",
                "warp-persist:$nextLeaseId",
                "tunnel-install:2",
                "route-persist:$nextLeaseId",
                "route-install",
                "route-active:$nextLeaseId",
                "warp-active:$nextLeaseId",
                "tunnel-close:3",
                "route-close",
                "route-clear:$nextLeaseId",
                "warp-clear:$nextLeaseId",
            ),
            events,
        )
    }

    private fun assertInitialRollbackEvents(events: List<String>, initialLeaseId: UUID) {
        assertEquals(
            listOf(
                "warp-persist:$initialLeaseId",
                "tunnel-install:1",
                "route-persist:$initialLeaseId",
                "tunnel-close:1",
            ),
            events,
        )
    }

    private fun assertRetriedRollbackEvents(events: List<String>, initialLeaseId: UUID) {
        assertEquals(
            listOf(
                "warp-persist:$initialLeaseId",
                "tunnel-install:1",
                "route-persist:$initialLeaseId",
                "tunnel-close:1",
                "tunnel-close:2",
                "route-close-pending",
                "route-clear:$initialLeaseId",
                "warp-clear:$initialLeaseId",
            ),
            events,
        )
    }
}
