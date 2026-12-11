package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceStartFailureRetryMatrixTest {
    private val caller = WindowsPipeCaller("S-1-5-21-100-200-300-1001", sessionId = 1, processId = 44, local = true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )

    @Test
    fun `pending journal failure does not activate routes and releases transition for retry`() {
        val events = mutableListOf<String>()
        var failFirstPersist = true
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist:$leaseId"
                if (failFirstPersist) {
                    failFirstPersist = false
                    error("disk unavailable")
                }
            }

            override fun markActive(leaseId: UUID) {
                events += "active:$leaseId"
            }

            override fun clear(leaseId: UUID) {
                events += "clear:$leaseId"
            }
        }
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan) = AutoCloseable { events += "routes-close" }.also {
                events += "routes-activate"
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val failedLease = UUID.randomUUID()
        val activeLease = UUID.randomUUID()

        assertThrows(IllegalStateException::class.java) { service.start(caller, failedLease, plan) }
        assertEquals(listOf("persist:$failedLease"), events)

        service.start(caller, activeLease, plan)
        service.stop(caller, activeLease)

        assertEquals(
            listOf(
                "persist:$failedLease",
                "persist:$activeLease",
                "routes-activate",
                "active:$activeLease",
                "routes-close",
                "clear:$activeLease",
            ),
            events,
        )
    }

    @Test
    fun `route configurator completed rollback clears pending journal before start retry`() {
        val events = mutableListOf<String>()
        var failFirstActivation = true
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist:$leaseId"
            }

            override fun markActive(leaseId: UUID) {
                events += "active:$leaseId"
            }

            override fun clear(leaseId: UUID) {
                events += "clear:$leaseId"
            }
        }
        val configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "routes-activate"
                if (failFirstActivation) {
                    failFirstActivation = false
                    throw RouteConfigurationException("activation failed after its own rollback")
                }
                return AutoCloseable { events += "routes-close" }
            }
        }
        val service = WindowsNetworkLeaseService(configurator, journal)
        val failedLease = UUID.randomUUID()
        val activeLease = UUID.randomUUID()

        assertThrows(RouteConfigurationException::class.java) { service.start(caller, failedLease, plan) }
        assertEquals(listOf("persist:$failedLease", "routes-activate", "clear:$failedLease"), events)

        service.start(caller, activeLease, plan)
        service.stop(caller, activeLease)

        assertEquals(
            listOf(
                "persist:$failedLease",
                "routes-activate",
                "clear:$failedLease",
                "persist:$activeLease",
                "routes-activate",
                "active:$activeLease",
                "routes-close",
                "clear:$activeLease",
            ),
            events,
        )
    }
}
