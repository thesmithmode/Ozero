package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceCleanupNoopTest {
    @Test
    fun `shutdown and disconnect cleanup are idempotent when service owns no lease or warp recovery`() {
        var journalCalls = 0
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                journalCalls++
            }
            override fun markActive(leaseId: UUID) {
                journalCalls++
            }
            override fun clear(leaseId: UUID) {
                journalCalls++
            }
        }
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("No lease should be activated")
            },
            journal = journal,
        )
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)

        service.stopForServiceShutdown()
        service.stop(caller, UUID.randomUUID())
        service.releaseAfterPipeDisconnect(caller)
        service.retryDisconnectedOwnerCleanup()

        assertEquals(0, journalCalls)
    }
}
