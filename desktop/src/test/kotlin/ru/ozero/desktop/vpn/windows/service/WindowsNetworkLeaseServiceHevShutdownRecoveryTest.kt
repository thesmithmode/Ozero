package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceHevShutdownRecoveryTest {
    @Test
    fun `shutdown retains route lease and journal until HEV process cleanup succeeds`() {
        val events = mutableListOf<String>()
        var processCloseAttempts = 0
        val process = object : WindowsHevServiceProcess {
            override fun isAlive(): Boolean {
                events += "process-alive"
                return true
            }
            override fun awaitExit(timeoutMillis: Long): Boolean {
                events += "process-await"
                return false
            }
            override fun exitCodeOrNull(): Int? = null
            override fun diagnosticTail(): String = ""
            override fun close() {
                processCloseAttempts++
                events += "process-close-$processCloseAttempts"
                if (processCloseAttempts == 1) throw IOException("HEV child stop is pending")
            }
        }
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "routes-start"
                    return AutoCloseable { events += "routes-close" }
                }
            },
            journal = object : WindowsNetworkLeaseJournal {
                override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                    events += "journal-pending"
                }
                override fun markActive(leaseId: UUID) {
                    events += "journal-active"
                }
                override fun clear(leaseId: UUID) {
                    events += "journal-clear"
                }
            },
            hevBackend = object : WindowsHevTunnelBackend {
                override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess {
                    events += "process-start"
                    return process
                }
            },
        )
        val request = startRequest()

        service.startHev(caller, request)

        assertThrows(IOException::class.java) { service.stopForServiceShutdown() }
        assertEquals(
            listOf(
                "journal-pending", "process-start", "process-await", "process-alive", "routes-start",
                "journal-active", "process-close-1",
            ),
            events,
        )

        service.stopForServiceShutdown()
        service.stopForServiceShutdown()

        assertEquals(
            listOf(
                "journal-pending", "process-start", "process-await", "process-alive", "routes-start",
                "journal-active", "process-close-1", "process-close-2", "routes-close", "journal-clear",
            ),
            events,
        )
        assertEquals(2, processCloseAttempts)
    }

    private fun startRequest() = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        mtu = 1500,
        ipv4Address = "198.18.0.1",
        ipv6Address = "fc00::1",
        udpMode = true,
        wintunRingCapacityBytes = 4_194_304,
        startupGraceMillis = 250,
        routePlan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1"),
            bypassRoutes = listOf("198.51.100.8/32"),
        ),
    )
}
