package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class WindowsNetworkLeaseServiceEntryGuardMatrixTest {
    private val caller = WindowsPipeCaller("S-1-5-21-10-20-30-1001", sessionId = 7, processId = 42, local = true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    @Test
    fun `route start rejects unauthenticated Linux marked and untyped WARP requests before journaling`() {
        val persisted = mutableListOf<UUID>()
        val service = service(persisted)
        val leaseId = UUID.randomUUID()

        assertThrows(IllegalArgumentException::class.java) {
            service.start(caller.copy(local = false), leaseId, plan)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.start(caller, leaseId, plan.copy(fwmark = 17))
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.start(
                caller,
                leaseId,
                plan.copy(
                    warpTelegramRoutes = listOf(
                        WarpTelegramRoute("ozeroWarp", "149.154.175.50/32"),
                    ),
                ),
            )
        }

        assertEquals(emptyList<UUID>(), persisted)
    }

    @Test
    fun `route start refuses a second active lease without replacing its owner`() {
        val persisted = mutableListOf<UUID>()
        val service = service(persisted)
        val first = UUID.randomUUID()
        val second = UUID.randomUUID()
        service.start(caller, first, plan)

        assertThrows(IllegalStateException::class.java) { service.start(caller, second, plan) }
        service.stop(caller, first)

        assertEquals(listOf(first), persisted)
    }

    @Test
    fun `recovery convenience overloads preserve required order and journal clearing`() {
        val events = mutableListOf<String>()
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("Recovery must not activate routes")
            },
            journal = object : WindowsRecoverableNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
                override fun markActive(leaseId: UUID) = Unit
                override fun clear(leaseId: UUID) = Unit
                override fun clearRecovered() {
                    events += "clear"
                }
            },
        )

        service.recoverBeforeAcceptingClients { events += "network-only" }
        service.recoverBeforeAcceptingClients(
            recoverWarpTunnel = { events += "warp" },
            recoverNetworkState = { events += "network" },
        )

        assertEquals(listOf("network-only", "clear", "warp", "network", "clear"), events)
    }

    private fun service(persisted: MutableList<UUID>) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = AutoCloseable {}
        },
        journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                persisted += leaseId
            }

            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        },
    )
}
