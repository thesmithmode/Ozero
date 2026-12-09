package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.io.IOException
import java.util.UUID

class WindowsNetworkLeaseServiceHevStartupRecoveryTest {
    private val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)

    @Test
    fun `exited HEV process retains startup journal until process cleanup retry succeeds`() {
        val events = mutableListOf<String>()
        var closeAttempts = 0
        val process = object : WindowsHevServiceProcess {
            override fun isAlive() = false
            override fun awaitExit(timeoutMillis: Long): Boolean {
                events += "await-exit"
                return true
            }
            override fun exitCodeOrNull(): Int? = 23
            override fun diagnosticTail(): String = "HEV failed during initialization"
            override fun close() {
                closeAttempts++
                events += "process-close-$closeAttempts"
                if (closeAttempts == 1) throw IOException("transient child cleanup failure")
            }
        }
        var routeActivations = 0
        val service = service(process, events) { routeActivations++ }
        val request = startRequest()

        val failure = assertThrows(IllegalStateException::class.java) {
            service.startHev(caller, request)
        }

        assertTrue(failure.message.orEmpty().contains("code 23"))
        assertEquals("transient child cleanup failure", failure.suppressed.single().message)
        assertEquals(
            listOf("journal-pending", "process-start", "await-exit", "process-close-1"),
            events,
        )
        assertEquals(0, routeActivations)

        service.stop(caller, request.leaseId)

        assertEquals(
            listOf(
                "journal-pending", "process-start", "await-exit", "process-close-1", "process-close-2",
                "journal-clear",
            ),
            events,
        )
        assertEquals(2, closeAttempts)
        assertEquals(0, routeActivations)
    }

    @Test
    fun `HEV process that vanishes during the startup grace is closed before route activation`() {
        val events = mutableListOf<String>()
        var closeAttempts = 0
        val process = object : WindowsHevServiceProcess {
            override fun isAlive(): Boolean {
                events += "alive-check"
                return false
            }
            override fun awaitExit(timeoutMillis: Long): Boolean {
                events += "await-timeout"
                return false
            }
            override fun exitCodeOrNull(): Int? = null
            override fun diagnosticTail(): String = ""
            override fun close() {
                closeAttempts++
                events += "process-close"
            }
        }
        var routeActivations = 0
        val service = service(process, events) { routeActivations++ }
        val request = startRequest()

        val failure = assertThrows(IllegalStateException::class.java) {
            service.startHev(caller, request)
        }

        assertEquals("HEV process did not remain alive after startup", failure.message)
        assertEquals(
            listOf(
                "journal-pending", "process-start", "await-timeout", "alive-check", "process-close", "journal-clear",
            ),
            events,
        )
        assertEquals(1, closeAttempts)
        assertEquals(0, routeActivations)
    }

    private fun service(
        process: WindowsHevServiceProcess,
        events: MutableList<String>,
        onRouteActivation: () -> Unit,
    ) = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                events += "route-activation"
                onRouteActivation()
                return AutoCloseable { events += "route-close" }
            }
        },
        journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
                events += "journal-pending"
            }
            override fun markActive(leaseId: UUID) = Unit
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
