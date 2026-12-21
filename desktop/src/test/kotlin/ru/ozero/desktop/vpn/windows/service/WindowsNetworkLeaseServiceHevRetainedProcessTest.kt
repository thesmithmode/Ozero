package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceHevRetainedProcessTest {
    @Test
    fun `backend startup failure retains its child until cleanup can be retried`() {
        val events = mutableListOf<String>()
        var closes = 0
        val process = object : WindowsHevServiceProcess {
            override fun isAlive() = true
            override fun awaitExit(timeoutMillis: Long): Boolean = error("Unexpected startup wait")
            override fun exitCodeOrNull(): Int? = null
            override fun close() {
                closes++
                events += "close-$closes"
                if (closes == 1) throw IOException("child still running")
            }
        }
        val startup = WindowsHevStartFailure(process, IOException("launch failed"))
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable = error("Unexpected route activation")
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                    events += "pending"
                }
                override fun markActive(leaseId: UUID) = error("Unexpected activation")
                override fun clear(leaseId: UUID) {
                    events += "clear"
                }
            },
            hevBackend = WindowsHevTunnelBackend { throw startup },
        )
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val request = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            proxyHost = "127.0.0.1",
            proxyPort = 1080,
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = null,
            udpMode = true,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = RoutePlan(
                interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                fwmark = null,
                tunnelRoutes = listOf("0.0.0.0/0"),
                bypassRoutes = listOf("198.51.100.8/32"),
            ),
        )

        assertSame(startup, assertThrows(WindowsHevStartFailure::class.java) { service.startHev(caller, request) })
        assertEquals("child still running", startup.suppressed.single().message)
        assertEquals(listOf("pending", "close-1"), events)
        service.stop(caller, request.leaseId)
        assertEquals(listOf("pending", "close-1", "close-2", "clear"), events)
    }
}
