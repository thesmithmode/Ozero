package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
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
