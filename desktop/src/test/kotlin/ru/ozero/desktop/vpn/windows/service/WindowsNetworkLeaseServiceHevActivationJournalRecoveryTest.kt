package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseServiceHevActivationJournalRecoveryTest {
    @Test
    fun `HEV activation journal failure retains process and routes until ordered cleanup retry`() {
        val events = mutableListOf<String>()
        val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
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
                events += "process-close-$processCloseAttempts"
                if (processCloseAttempts == 1) throw IOException("HEV process cleanup is pending")
            }
        }
        val request = startRequest()
        var starts = 0
        var routeCloses = 0
        val service = WindowsNetworkLeaseService(
            configurator = object : RouteConfigurator {
                override fun activate(plan: RoutePlan): AutoCloseable {
                    events += "route-activate"
                    return AutoCloseable {
                        routeCloses++
                        events += "route-close"
                    }
                }
            },
            journal = failingActivationJournal(events),
            hevBackend = object : WindowsHevTunnelBackend {
                override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess {
                    starts++
                    events += "process-start"
                    return process
                }
            },
        )

        val failure = assertThrows(IOException::class.java) { service.startHev(caller, request) }

        assertEquals("HEV active state could not be persisted", failure.message)
        assertEquals("HEV process cleanup is pending", failure.suppressed.single().message)
        assertEquals(
            listOf(
                "journal-pending", "process-start", "process-await", "route-activate", "journal-active",
                "process-close-1",
            ),
            events,
        )
        assertThrows(IllegalStateException::class.java) { service.startHev(caller, startRequest()) }
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
        assertEquals(0, routeCloses)

        service.stop(caller, request.leaseId)

        assertEquals(
            listOf(
                "journal-pending", "process-start", "process-await", "route-activate", "journal-active",
                "process-close-1", "process-close-2", "route-close", "journal-clear",
            ),
            events,
        )
        assertEquals(1, starts)
        assertEquals(2, processCloseAttempts)
        assertEquals(1, routeCloses)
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

    private fun failingActivationJournal(events: MutableList<String>): WindowsNetworkLeaseJournal =
        object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal-pending"
            }
            override fun markActive(leaseId: UUID) {
                events += "journal-active"
                throw IOException("HEV active state could not be persisted")
            }
            override fun clear(leaseId: UUID) {
                events += "journal-clear"
            }
        }
}
