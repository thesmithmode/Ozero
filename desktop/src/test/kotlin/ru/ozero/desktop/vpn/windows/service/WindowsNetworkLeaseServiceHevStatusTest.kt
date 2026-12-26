package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.UUID

class WindowsNetworkLeaseServiceHevStatusTest {
    private val caller = WindowsPipeCaller("S-1-5-21-12-34-56-1001", 3, 812, local = true)

    @Test
    fun `running HEV status is null and foreign caller cannot query the owned process`() {
        val events = mutableListOf<String>()
        var diagnosticReads = 0
        val service = service(
            events = events,
            exitCode = null,
            diagnostic = {
                diagnosticReads++
                "still running"
            },
        )
        val request = startRequest()
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
        service.startHev(caller, request)

        assertNull(service.hevExitCode(caller, request.leaseId))
        assertEquals(request.interfaceName, service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV))
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.WARP)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.verifyLease(caller, UUID.randomUUID(), WindowsVerifiedLeaseKind.HEV)
        }
        assertThrows(IllegalArgumentException::class.java) {
            service.hevExitCode(caller.copy(userSid = "S-1-5-21-12-34-56-1002"), request.leaseId)
        }

        assertEquals(0, diagnosticReads)
        assertEquals(listOf("journal-pending", "process-start", "routes-active", "journal-active"), events)
        service.stop(caller, request.leaseId)
        assertNull(service.hevExitCode(caller, request.leaseId))
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
    }

    @Test
    fun `exited HEV status records only the bounded diagnostic tail without ending the lease`() {
        val events = mutableListOf<String>()
        val failures = mutableListOf<Pair<String, String>>()
        val service = service(
            events = events,
            exitCode = 23,
            diagnostic = { "x".repeat(5_000) + "tail-marker" },
            failureRecorder = { category, failure -> failures += category to failure.message.orEmpty() },
        )
        val request = startRequest()
        service.startHev(caller, request)
        assertThrows(IllegalStateException::class.java) {
            service.verifyLease(caller, request.leaseId, WindowsVerifiedLeaseKind.HEV)
        }
        val beforeRead = events.toList()

        assertEquals(23, service.hevExitCode(caller, request.leaseId))

        assertEquals(beforeRead, events)
        assertEquals(1, failures.size)
        assertEquals("HEV_NATIVE", failures.single().first)
        val detail = failures.single().second.substringAfter("; native output: ")
        assertEquals(4_096, detail.length)
        assertTrue(detail.endsWith("tail-marker"))

        service.stop(caller, request.leaseId)
        assertEquals(listOf("process-close", "routes-close", "journal-clear"), events.takeLast(3))
    }

    @Test
    fun `nested HEV startup is rejected and exit remains observable without a diagnostic journal`() {
        val events = mutableListOf<String>()
        val request = startRequest()
        lateinit var service: WindowsNetworkLeaseService
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "pending"
                assertThrows(IllegalStateException::class.java) { service.startHev(caller, startRequest()) }
            }
            override fun markActive(leaseId: UUID) {
                events += "active"
            }
            override fun clear(leaseId: UUID) {
                assertEquals(request.leaseId, leaseId)
                events += "clear"
            }
        }
        service = service(events, 71, { "exit" }, journalOverride = journal)
        service.startHev(caller, request)
        assertEquals(71, service.hevExitCode(caller, request.leaseId))
        service.stopForServiceShutdown()
        assertEquals(
            listOf("pending", "process-start", "routes-active", "active", "process-close", "routes-close", "clear"),
            events,
        )
    }

    private fun service(
        events: MutableList<String>,
        exitCode: Int?,
        diagnostic: () -> String,
        failureRecorder: (String, Throwable) -> Unit = { _, _ -> },
        journalOverride: WindowsNetworkLeaseJournal? = null,
    ) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "routes-active"
                return AutoCloseable { events += "routes-close" }
            }
        },
        journal = journalOverride ?: object : WindowsNetworkLeaseJournal, WindowsFailureJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal-pending"
            }
            override fun markActive(leaseId: UUID) {
                events += "journal-active"
            }
            override fun clear(leaseId: UUID) {
                events += "journal-clear"
            }
            override fun recordFailure(category: String, failure: Throwable) = failureRecorder(category, failure)
        },
        hevBackend = object : WindowsHevTunnelBackend {
            override fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev) =
                object : WindowsHevServiceProcess {
                    override fun isAlive() = true
                    override fun awaitExit(timeoutMillis: Long) = false
                    override fun exitCodeOrNull() = exitCode
                    override fun diagnosticTail() = diagnostic()
                    override fun close() {
                        events += "process-close"
                    }
                }.also { events += "process-start" }
        },
    )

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
