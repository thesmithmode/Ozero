package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsHevLeaseCancellationTest {
    private val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", 1, 44, true)
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )
    private val request = WindowsNetworkBrokerProtocol.Request.StartHev(
        requestId = UUID.randomUUID(),
        leaseId = UUID.randomUUID(),
        proxyHost = "127.0.0.1",
        proxyPort = 1080,
        interfaceName = plan.interfaceName,
        mtu = 1500,
        ipv4Address = "198.18.0.1",
        ipv6Address = null,
        udpMode = true,
        wintunRingCapacityBytes = 4_194_304,
        startupGraceMillis = 250,
        routePlan = plan,
    )
    private val events = mutableListOf<String>()
    private val failures = mutableMapOf<String, Throwable>()
    private var exitCode: Int? = null
    private var reported: String? = null

    private fun step(event: String) {
        events += event
        failures.remove(event)?.let { throw it }
    }

    private val process = object : WindowsHevServiceProcess {
        override fun awaitExit(timeoutMillis: Long): Boolean {
            assertEquals(request.startupGraceMillis, timeoutMillis)
            step("grace")
            return false
        }
        override fun isAlive() = true
        override fun exitCodeOrNull() = exitCode
        override fun diagnosticTail() = "   \n"
        override fun close() = step("process.close")
    }
    private val journal = object : WindowsNetworkLeaseJournal, WindowsFailureJournal {
        override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = step("pending")
        override fun markActive(leaseId: UUID) = step("active")
        override fun clear(leaseId: UUID) {
            assertEquals(request.leaseId, leaseId)
            step("clear")
        }
        override fun recordFailure(category: String, failure: Throwable) {
            assertEquals("HEV_NATIVE", category)
            reported = failure.message
        }
    }
    private val service = WindowsNetworkLeaseService(
        configurator = object : RouteConfigurator {
            override fun activate(plan: RoutePlan): AutoCloseable {
                step("route.open")
                return AutoCloseable { step("route.close") }
            }
        },
        journal = journal,
        hevBackend = WindowsHevTunnelBackend {
            step("launch")
            process
        },
    )

    private fun start() = service.startHev(caller, request)

    @Test
    fun `backend cancellation with retained process keeps the owner observable until disconnect retry`() {
        val cancelled = CancellationException("during launch")
        val failed = WindowsHevStartFailure(process, cancelled)
        val busy = IOException("process busy")
        failures["launch"] = failed
        failures["process.close"] = busy
        assertSame(failed, assertThrows(WindowsHevStartFailure::class.java) { start() })
        assertSame(cancelled, failed.cause)
        assertSame(busy, failed.suppressed.single())
        assertEquals(listOf("pending", "launch", "process.close"), events)
        assertThrows(IllegalStateException::class.java) { start() }
        assertThrows(IllegalArgumentException::class.java) { service.hevExitCode(caller, UUID.randomUUID()) }
        service.releaseAfterPipeDisconnect(caller.copy(sessionId = 2))
        exitCode = 17
        assertEquals(17, service.hevExitCode(caller, request.leaseId))
        assertEquals("Service-owned HEV process exited with code 17", reported)
        service.retryDisconnectedOwnerCleanup()
        assertEquals(listOf("pending", "launch", "process.close", "process.close", "clear"), events)
        assertNull(service.hevExitCode(caller, request.leaseId))
    }

    @Test
    fun `cancel before launch and after spawn unwind only acquired resources`() {
        for ((event, expected) in mapOf(
            "pending" to listOf("pending"),
            "launch" to listOf("pending", "launch", "clear"),
            "grace" to listOf("pending", "launch", "grace", "process.close", "clear"),
        )) {
            events.clear()
            val cancel = CancellationException(event)
            failures[event] = cancel
            assertSame(cancel, assertThrows(CancellationException::class.java) { start() })
            service.stopForServiceShutdown()
            assertEquals(expected, events)
        }
        events.clear()
        start()
        service.stop(caller, request.leaseId)
        assertEquals(listOf("active", "process.close", "route.close", "clear"), events.takeLast(4))
    }

    @Test
    fun `partial routes remain guarded across consecutive process and route cleanup failures`() {
        val pending = RouteConfigurationException("partial", pendingCleanup = AutoCloseable { step("route.undo") })
        val busy = IOException("cannot stop process yet")
        val cancel = CancellationException("route undo interrupted")
        failures["route.open"] = pending
        failures["process.close"] = busy
        failures["route.undo"] = cancel
        assertSame(pending, assertThrows(RouteConfigurationException::class.java) { start() })
        assertSame(busy, pending.suppressed.single())
        assertFalse("route.undo" in events)
        assertSame(
            cancel,
            assertThrows(CancellationException::class.java) {
                service.releaseAfterPipeDisconnect(caller)
            }
        )
        assertFalse("clear" in events)
        assertThrows(IllegalStateException::class.java) { start() }
        service.retryDisconnectedOwnerCleanup()
        assertEquals(
            listOf("process.close", "process.close", "route.undo", "route.undo", "clear"),
            events.takeLast(5),
        )
        assertEquals(2, events.count { it == "process.close" })
        assertEquals(1, events.count { it == "launch" })
        assertEquals(2, events.count { it == "route.undo" })
    }

    @Test
    fun `cancelled publication preserves journal failure without pretending the closed process is active`() {
        val cancel = CancellationException("publish")
        val disk = IOException("cannot remove journal")
        failures["active"] = cancel
        failures["clear"] = disk
        assertSame(cancel, assertThrows(CancellationException::class.java) { start() })
        assertSame(disk, cancel.suppressed.single())
        service.stopForServiceShutdown()
        assertEquals(listOf("active", "process.close", "route.close", "clear"), events.takeLast(4))
        service.recoverBeforeAcceptingClients { step("recover") }
        assertEquals("recover", events.last())
        assertEquals(1, events.count { it == "process.close" })
    }

    @Test
    fun `marked plan is refused even when the typed interface identity matches`() {
        val invalid = request.copy(routePlan = plan.copy(fwmark = 42))
        assertThrows(IllegalArgumentException::class.java) { service.startHev(caller, invalid) }
        assertEquals(emptyList<String>(), events)
    }
}
