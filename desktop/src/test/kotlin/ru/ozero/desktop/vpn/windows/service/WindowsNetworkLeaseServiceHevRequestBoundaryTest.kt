package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceHevRequestBoundaryTest {
    private val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)

    @Test
    fun `HEV rejects mismatched typed tunnel plan before journal or backend operations`() {
        val events = mutableListOf<String>()
        val service = service(events)
        val request = request().copy(
            routePlan = request().routePlan.copy(interfaceName = "ozero-other"),
        )

        val failure = assertThrows(IllegalArgumentException::class.java) { service.startHev(caller, request) }

        assertEquals("HEV route plan must belong to its typed tunnel identity", failure.message)
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `HEV reports unavailable backend before writing a pending lease`() {
        val events = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            service(events).startHev(caller, request())
        }

        assertEquals("Windows HEV service backend is unavailable", failure.message)
        assertEquals(emptyList<String>(), events)
    }

    private fun service(events: MutableList<String>) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable = error("invalid request must not activate routes")
        },
        journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "persist"
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                events += "clear"
            }
        },
    )

    private fun request(): WindowsNetworkBrokerProtocol.Request.StartHev {
        val interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE
        return WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = interfaceName,
            mtu = 1500,
            ipv4Address = "198.18.0.1/32",
            ipv6Address = null,
            udpMode = false,
            wintunRingCapacityBytes = 1_048_576,
            startupGraceMillis = 250,
            routePlan = RoutePlan(
                interfaceName = interfaceName,
                fwmark = null,
                tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
                bypassRoutes = listOf("198.51.100.8/32"),
            ),
        )
    }
}
