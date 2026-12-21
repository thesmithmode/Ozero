package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceCallerIsolationTest {
    @Test
    fun `foreign and noninteractive callers cannot stop or disconnect an owned route lease`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-10-20-30-1001", 2, 42, local = true)
        val leaseId = UUID.randomUUID()
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.8/32"),
        )
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "activate"
                    return AutoCloseable { events += "close" }
                }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                    events += "pending"
                }
                override fun markActive(leaseId: UUID) {
                    events += "active"
                }
                override fun clear(leaseId: UUID) {
                    events += "clear"
                }
            },
        )
        service.start(caller, leaseId, plan)
        val foreignCallers = listOf(
            caller.copy(userSid = "S-1-5-21-10-20-30-1002"),
            caller.copy(sessionId = 3),
            caller.copy(processId = 43),
            caller.copy(local = false),
            caller.copy(sessionId = 0),
        )
        for (foreign in foreignCallers) {
            assertThrows(IllegalArgumentException::class.java) { service.stop(foreign, leaseId) }
            service.releaseAfterPipeDisconnect(foreign)
        }
        assertThrows(IllegalArgumentException::class.java) { service.stop(caller, UUID.randomUUID()) }
        assertEquals(listOf("pending", "activate", "active"), events)
        service.stop(caller, leaseId)
        assertEquals(listOf("pending", "activate", "active", "close", "clear"), events)
    }
}
