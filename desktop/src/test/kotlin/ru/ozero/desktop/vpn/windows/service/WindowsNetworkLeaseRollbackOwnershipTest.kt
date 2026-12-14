package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsNetworkLeaseRollbackOwnershipTest {
    private val owner = WindowsPipeCaller("S-1-5-21-1-2-3-1001", 1, 44, true)
    private val stranger = owner.copy(processId = 45)
    private val id = UUID.randomUUID()
    private val plan = RoutePlan(
        interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
        fwmark = null,
        tunnelRoutes = listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
    )
    private val events = mutableListOf<String>()
    private val failures = mutableMapOf<String, Throwable>()
    private var onTransition: (String) -> Unit = {}

    private fun step(event: String) {
        events += event
        onTransition(event)
        failures.remove(event)?.let { throw it }
    }

    private val journal = object : WindowsNetworkLeaseJournal {
        override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) {
            assertEquals(owner.userSid, ownerSid)
            step("prepare")
        }
        override fun markActive(leaseId: UUID) = step("commit")
        override fun clear(leaseId: UUID) {
            assertEquals(id, leaseId)
            step("clear")
        }
    }
    private val routes = object : RouteConfigurator {
        override fun activate(plan: RoutePlan): AutoCloseable {
            step("activate")
            return AutoCloseable { step("release") }
        }
    }
    private val service = WindowsNetworkLeaseService(routes, journal)

    private fun start() = service.start(owner, id, plan)

    private fun checkExclusiveOwnership() {
        val before = events.toList()
        service.releaseAfterPipeDisconnect(stranger)
        assertThrows(IllegalArgumentException::class.java) { service.stop(stranger, id) }
        assertThrows(IllegalArgumentException::class.java) { service.stop(owner, UUID.randomUUID()) }
        assertThrows(IllegalStateException::class.java) { service.start(stranger, UUID.randomUUID(), plan) }
        assertEquals(before, events)
    }

    @Test
    fun `activation failure with partial state completes rollback before permitting immediate reuse`() {
        val failure = RouteConfigurationException("partial", pendingCleanup = AutoCloseable { step("undo") })
        failures["activate"] = failure
        assertSame(failure, assertThrows(RouteConfigurationException::class.java) { start() })
        assertEquals(0, failure.suppressed.size)
        service.retryDisconnectedOwnerCleanup()
        assertEquals(listOf("prepare", "activate", "undo", "clear"), events)
        events.clear()
        start()
        service.releaseAfterPipeDisconnect(owner)
        assertEquals(listOf("prepare", "activate", "commit", "release", "clear"), events)
    }

    @Test
    fun `cancelled rollback and failed disconnect preserve ownership until both resource and journal are clean`() {
        var restored = false
        val partial = RouteConfigurationException(
            "route failure",
            pendingCleanup = AutoCloseable {
                if (!restored) {
                    step("restore")
                    restored = true
                }
            },
        )
        val cancel = CancellationException("during cleanup")
        val disk = IOException("clear failed")
        failures["activate"] = partial
        failures["restore"] = cancel
        failures["clear"] = disk
        assertSame(partial, assertThrows(RouteConfigurationException::class.java) { start() })
        assertSame(cancel, partial.suppressed.single())
        assertEquals(listOf("prepare", "activate", "restore"), events)
        checkExclusiveOwnership()
        assertSame(disk, assertThrows(IOException::class.java) { service.releaseAfterPipeDisconnect(owner) })
        checkExclusiveOwnership()
        service.retryDisconnectedOwnerCleanup()
        service.stopForServiceShutdown()
        assertEquals(listOf("prepare", "activate", "restore", "restore", "clear", "clear"), events)
        start()
        service.stop(owner, id)
    }

    @Test
    fun `journal clear failure after rollback retains retry handle even when activation never returned`() {
        val partial = RouteConfigurationException("route failure", pendingCleanup = AutoCloseable { step("restore") })
        val disk = IOException("record busy")
        failures["activate"] = partial
        failures["clear"] = disk
        assertSame(partial, assertThrows(RouteConfigurationException::class.java) { start() })
        assertSame(disk, partial.suppressed.single())
        checkExclusiveOwnership()
        service.stopForServiceShutdown()
        service.stop(owner, id)
        assertEquals(listOf("prepare", "activate", "restore", "clear", "restore", "clear"), events)
    }

    @Test
    fun `completed internal rollback preserves the route error when journal cleanup also fails`() {
        val rolledBack = RouteConfigurationException("activation refused")
        val disk = IOException("disk")
        failures["activate"] = rolledBack
        failures["clear"] = disk
        assertSame(rolledBack, assertThrows(RouteConfigurationException::class.java) { start() })
        assertSame(disk, rolledBack.suppressed.single())
        service.stopForServiceShutdown()
        assertEquals(listOf("prepare", "activate", "clear"), events)
        service.recoverBeforeAcceptingClients { step("recover") }
        assertEquals("recover", events.last())
    }

    @Test
    fun `interruption while committing unwinds routes before clearing intent without publishing a lease`() {
        val cancel = CancellationException("commit cancelled")
        failures["commit"] = cancel
        assertSame(cancel, assertThrows(CancellationException::class.java) { start() })
        service.stop(owner, id)
        assertEquals(listOf("prepare", "activate", "commit", "release", "clear"), events)
        start()
        service.stopForServiceShutdown()
        assertEquals(2, events.count { it == "release" })
    }

    @Test
    fun `callbacks cannot recursively start stop or recover while another transition owns the registry`() {
        val verified = mutableListOf<String>()
        onTransition = { event ->
            assertThrows(IllegalStateException::class.java) { start() }
            assertThrows(IllegalStateException::class.java) {
                service.recoverBeforeAcceptingClients { throw AssertionError("unexpected recovery") }
            }
            if (event == "release" || event == "clear") {
                assertThrows(IllegalStateException::class.java) { service.stop(owner, id) }
                assertThrows(IllegalStateException::class.java) { service.stopForServiceShutdown() }
            }
            verified += event
        }
        start()
        service.stop(owner, id)
        assertEquals(listOf("prepare", "activate", "commit", "release", "clear"), verified)
        assertEquals(verified, events)
    }

    @Test
    fun `failed orphan recovery stops at first error and restarts in protection order`() {
        for (stage in listOf("process", "tunnel", "network")) {
            events.clear()
            val cancel = CancellationException(stage)
            failures[stage] = cancel
            fun recover() = service.recoverBeforeAcceptingClients(
                recoverHevProcesses = { step("process") },
                recoverWarpTunnel = { step("tunnel") },
                recoverNetworkState = { step("network") },
            )
            assertSame(cancel, assertThrows(CancellationException::class.java) { recover() })
            val order = listOf("process", "tunnel", "network")
            assertEquals(order.take(order.indexOf(stage) + 1), events)
            events.clear()
            recover()
            assertEquals(order, events)
        }
    }
}
