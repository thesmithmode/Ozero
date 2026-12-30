package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceHevRouteRollbackRecoveryTest {
    @Test
    fun `failed HEV route activation retains pending cleanup and blocks another lease until retry`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
        val request = startRequest()
        var processCloseAttempts = 0
        val process = object : WindowsHevServiceProcess {
            override fun isAlive(): Boolean = true
            override fun awaitExit(timeoutMillis: Long): Boolean {
                events += "process-await"
                return false
            }
            override fun exitCodeOrNull(): Int? = null
            override fun diagnosticTail(): String = ""
            override fun close() {
                processCloseAttempts++
                events += "process-close"
            }
        }
        var routeCleanupAttempts = 0
        val pendingRouteCleanup = AutoCloseable {
            routeCleanupAttempts++
            events += "route-cleanup-$routeCleanupAttempts"
            if (routeCleanupAttempts == 1) throw IOException("route rollback is pending")
        }
        var processStarts = 0
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "route-activate"
                    throw RouteConfigurationException(
                        "HEV route activation failed after rollback",
                        pendingCleanup = pendingRouteCleanup,
                    )
                }
            },
            journal = rollbackJournal(events),
            hevBackend = object : WindowsHevTunnelBackend {
                override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess {
                    processStarts++
                    events += "process-start"
                    return process
                }
            },
        )

        val failure = assertThrows(RouteConfigurationException::class.java) {
            service.startHev(caller, request)
        }

        assertEquals("HEV route activation failed after rollback", failure.message)
        assertEquals("route rollback is pending", failure.suppressed.single().message)
        assertEquals(
            listOf(
                "journal-pending", "process-start", "process-await", "route-activate", "process-close",
                "route-cleanup-1",
            ),
            events,
        )
        assertThrows(IllegalStateException::class.java) {
            service.startHev(caller, startRequest())
        }

        service.stop(caller, request.leaseId)

        assertEquals(
            listOf(
                "journal-pending", "process-start", "process-await", "route-activate", "process-close",
                "route-cleanup-1", "route-cleanup-2", "journal-clear",
            ),
            events,
        )
        assertEquals(1, processStarts)
        assertEquals(1, processCloseAttempts)
        assertEquals(2, routeCleanupAttempts)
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

    private fun rollbackJournal(events: MutableList<String>): WindowsNetworkLeaseJournal =
        object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal-pending"
            }
            override fun markActive(leaseId: UUID) = error("failed activation cannot mark active")
            override fun clear(leaseId: UUID) {
                events += "journal-clear"
            }
        }
}
