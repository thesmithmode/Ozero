package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class WindowsWarpPolicyRecoveryMatrixTest {
    private val caller = WindowsPipeCaller("S-1-5-21-1-2-3-1001", sessionId = 1, processId = 44, local = true)
    private val lease = UUID.randomUUID()
    private val attachment = UUID.randomUUID()
    private val events = mutableListOf<String>()
    private val stages = mutableListOf<WindowsWarpStartupStage>()
    private val faults = mutableMapOf<String, Throwable>()

    private fun record(event: String) {
        events += event
        faults.remove(event)?.let { throw it }
    }

    private val routes = object : RouteConfigurator {
        override fun activate(plan: RoutePlan): AutoCloseable {
            record("routes.open")
            return AutoCloseable { record("routes.close") }
        }
    }
    private val journal = object : WindowsNetworkLeaseJournal {
        override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = record("routes.pending")
        override fun markActive(leaseId: UUID) = record("routes.active")
        override fun clear(leaseId: UUID) = record("routes.clear")
    }
    private val warpJournal = object : WindowsWarpTunnelJournal {
        override fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String) = record("warp.pending")
        override fun markWarpActive(leaseId: UUID) = record("warp.active")
        override fun clearWarp(leaseId: UUID) = record("warp.clear")
        override fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend) = record("warp.reconcile")
    }
    private val backend = object : WindowsWarpTunnelBackend {
        override fun validateAndBuildPlan(
            configIni: String,
            tunnelName: String,
            bypassLan: Boolean,
            egressOnly: Boolean,
        ) = plan(tunnelName, egressOnly)

        override fun install(configIni: String, tunnelName: String): AutoCloseable {
            record("warp.install")
            return AutoCloseable { record("warp.close") }
        }
        override fun awaitHandshake(tunnelName: String, installedAt: Long): Boolean {
            record("handshake")
            return true
        }
        override fun recover(tunnelName: String) = record("warp.recover")
    }
    private val service = WindowsNetworkLeaseService(
        configurator = routes, journal = journal, warpBackend = backend, warpJournal = warpJournal,
    )

    private fun plan(name: String, egress: Boolean) = RoutePlan(
        interfaceName = name,
        fwmark = null,
        tunnelRoutes = if (egress) emptyList() else listOf("0.0.0.0/0"),
        bypassRoutes = listOf("198.51.100.8/32"),
        egressOnly = egress,
        warpTelegramRoutes = listOf(WarpTelegramRoute(name, "149.154.175.50/32")),
    )

    private fun start(egress: Boolean = true): String =
        service.startWarp(caller, lease, "fixture", false, egress, stages::add)

    @Test
    fun `a full tunnel backend cannot silently drop a requested LAN bypass`() {
        val failure = assertThrows(IllegalArgumentException::class.java) {
            service.startWarp(caller, lease, "fixture", true, false, stages::add)
        }
        assertTrue(failure.message.orEmpty().contains("outside its service-owned tunnel identity"))
        assertEquals(WindowsWarpStartupStage.FAILED_PLAN_VALIDATION, stages.last())
        assertTrue(events.isEmpty())
    }

    @Test
    fun `clean rollback after policy activation refusal permits immediate reattachment`() {
        val policy = plan(start(), false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        events.clear()
        val denied = IOException("route refused")
        faults["routes.open"] = denied
        val failure = assertThrows(IOException::class.java) {
            service.attachWarpPolicy(caller, lease, attachment, policy)
        }
        assertSame(denied, failure)
        assertTrue(failure.suppressed.isEmpty())
        assertEquals(listOf("routes.pending", "routes.open", "routes.clear"), events)

        events.clear()
        service.attachWarpPolicy(caller, lease, attachment, policy)
        service.detachWarpPolicy(caller, lease, attachment)
        assertEquals(listOf("routes.pending", "routes.open", "routes.active", "routes.close", "routes.clear"), events)
        service.stop(caller, lease)
    }

    @Test
    fun `cancel during full tunnel handshake keeps routes guarded until retry closes the tunnel`() {
        val cancelled = CancellationException("client left")
        val busy = IOException("tunnel busy")
        faults["handshake"] = cancelled
        faults["warp.close"] = busy
        assertSame(cancelled, assertThrows(CancellationException::class.java) { start(false) })
        assertSame(busy, cancelled.suppressed.single())
        assertEquals(WindowsWarpStartupStage.FAILURE_CLEANUP_INCOMPLETE, stages.last())
        assertFalse("routes.close" in events)
        assertFalse("warp.clear" in events)
        assertThrows(IllegalStateException::class.java) { start() }
        service.stop(caller, lease)
        assertTrue(events.indexOf("routes.close") > events.lastIndexOf("warp.close"))
        assertEquals(1, events.count { it == "routes.clear" })
        assertEquals(1, events.count { it == "warp.clear" })
        start()
        service.stop(caller, lease)
    }

    @Test
    fun `journal clearing failure after partial activation blocks replacement until explicit detach`() {
        val name = start()
        val policy = plan(name, false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        for (partial in listOf(false, true)) {
            val cleanup = if (partial) AutoCloseable { record("pending.close") } else null
            val failure = RouteConfigurationException("routes rejected", pendingCleanup = cleanup)
            val blocked = IOException("journal busy")
            faults["routes.open"] = failure
            faults["routes.clear"] = blocked
            events.clear()
            assertSame(
                failure,
                assertThrows(RouteConfigurationException::class.java) {
                    service.attachWarpPolicy(caller, lease, attachment, policy)
                }
            )
            assertSame(blocked, failure.suppressed.single())
            assertThrows(IllegalArgumentException::class.java) {
                service.attachWarpPolicy(caller, lease, UUID.randomUUID(), policy)
            }
            assertThrows(IllegalArgumentException::class.java) {
                service.detachWarpPolicy(caller, lease, UUID.randomUUID())
            }
            service.detachWarpPolicy(caller, lease, attachment)
            service.detachWarpPolicy(caller, lease, attachment)
            assertEquals(if (partial) 1 else 0, events.count { it == "pending.close" })
            assertEquals(2, events.count { it == "routes.clear" })
            assertFalse("warp.close" in events)
            service.attachWarpPolicy(caller, lease, attachment, policy)
            service.detachWarpPolicy(caller, lease, attachment)
            assertEquals(1, events.count { it == "routes.close" })
        }
        service.stop(caller, lease)
    }

    @Test
    fun `pending journal refusal and wrong policy identities cannot acquire routes`() {
        val name = start()
        val policy = plan(name, false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        events.clear()
        for (invalid in listOf(
            policy.copy(interfaceName = name),
            policy.copy(warpTelegramRoutes = emptyList()),
            policy.copy(warpTelegramRoutes = listOf(WarpTelegramRoute("ozero000000000", "149.154.175.50/32"))),
            policy.copy(externalTunnel = true),
            policy.copy(fwmark = RoutePlan.MARKED_PROXY_FWMARK),
            plan(name, true),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                service.attachWarpPolicy(caller, lease, attachment, invalid)
            }
        }
        assertThrows(IllegalArgumentException::class.java) { service.attachWarpPolicy(caller, lease, lease, policy) }
        assertTrue(events.isEmpty())
        val fault = IOException("journal unavailable")
        faults["routes.pending"] = fault
        assertSame(
            fault,
            assertThrows(IOException::class.java) {
                service.attachWarpPolicy(caller, lease, attachment, policy)
            }
        )
        assertEquals(listOf("routes.pending"), events)
        service.attachWarpPolicy(caller, lease, attachment, policy)
        service.stop(caller, lease)
        assertEquals(1, events.count { it == "routes.close" })
    }

    @Test
    fun `missing service dependencies and incompatible backend plans cannot stage a tunnel`() {
        val noBackend = WindowsNetworkLeaseService(routes, journal, warpJournal = warpJournal)
        val noJournal = WindowsNetworkLeaseService(routes, journal, warpBackend = backend)
        for (incomplete in listOf(noBackend, noJournal)) {
            incomplete.retryDisconnectedOwnerCleanup()
            assertThrows(IllegalStateException::class.java) {
                incomplete.startWarp(caller, lease, "fixture", false, true)
            }
        }
        val invalidPlans = listOf<Pair<Boolean, (RoutePlan) -> RoutePlan>>(
            true to { it.copy(fwmark = RoutePlan.MARKED_PROXY_FWMARK) },
            true to { plan(it.interfaceName, false) },
            false to { it.copy(bypassLan = true) },
        )
        invalidPlans.forEach { (egress, transform) ->
            val altered = object : WindowsWarpTunnelBackend by backend {
                override fun validateAndBuildPlan(
                    configIni: String,
                    tunnelName: String,
                    bypassLan: Boolean,
                    egressOnly: Boolean,
                ) = transform(plan(tunnelName, egressOnly))
            }
            val host = WindowsNetworkLeaseService(routes, journal, warpJournal = warpJournal, warpBackend = altered)
            assertThrows(IllegalArgumentException::class.java) {
                host.startWarp(caller, lease, "fixture", false, egress, stages::add)
            }
            assertEquals(WindowsWarpStartupStage.FAILED_PLAN_VALIDATION, stages.last())
        }
        assertTrue(events.isEmpty())
    }

    @Test
    fun `handshake failure retains each failed cleanup checkpoint until service shutdown retry`() {
        for (checkpoint in listOf("routes.close", "warp.clear", "routes.clear")) {
            events.clear()
            val failure = IOException("handshake")
            val pending = IOException(checkpoint)
            faults["handshake"] = failure
            faults[checkpoint] = pending
            assertSame(failure, assertThrows(IOException::class.java) { start(false) })
            assertSame(pending, failure.suppressed.single())
            assertEquals(WindowsWarpStartupStage.FAILURE_CLEANUP_INCOMPLETE, stages.last())
            if (checkpoint == "routes.close") assertFalse("warp.clear" in events)
            if (checkpoint != "routes.clear") assertFalse("routes.clear" in events)
            service.stopForServiceShutdown()
            assertEquals(2, events.count { it == checkpoint })
            val completed = events.toList()
            service.stopForServiceShutdown()
            assertEquals(completed, events)
        }
    }

    @Test
    fun `policy requires an egress tunnel and cannot attach to an ordinary route lease`() {
        val name = start(false)
        val policy = plan(name, false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        assertThrows(IllegalArgumentException::class.java) {
            service.attachWarpPolicy(caller, lease, attachment, policy)
        }
        service.stop(caller, lease)
        service.start(caller, lease, policy.copy(warpTelegramRoutes = emptyList()))
        assertThrows(IllegalArgumentException::class.java) {
            service.attachWarpPolicy(caller, lease, attachment, policy)
        }
        service.stop(caller, lease)
    }

    @Test
    fun `policy rollback closes a partial activation before removing its journal entry`() {
        val name = start()
        val policy = plan(name, false).copy(interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE)
        val failure = RouteConfigurationException("partial", pendingCleanup = AutoCloseable { record("partial.close") })
        faults["routes.open"] = failure
        events.clear()
        assertSame(
            failure,
            assertThrows(RouteConfigurationException::class.java) {
                service.attachWarpPolicy(caller, lease, attachment, policy)
            }
        )
        assertEquals(listOf("routes.pending", "routes.open", "partial.close", "routes.clear"), events)
        assertTrue(failure.suppressed.isEmpty())
        service.attachWarpPolicy(caller, lease, attachment, policy)
        service.releaseAfterPipeDisconnect(caller)
        assertEquals(1, events.count { it == "partial.close" })
        assertEquals(1, events.count { it == "routes.close" })
        assertEquals(1, events.count { it == "warp.close" })
    }
}
