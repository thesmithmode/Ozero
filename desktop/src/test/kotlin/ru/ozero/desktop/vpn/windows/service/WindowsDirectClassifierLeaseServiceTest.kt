package ru.ozero.desktop.vpn.windows.service

import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class WindowsDirectClassifierLeaseServiceTest {
    private val owner = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val classifierId = UUID.randomUUID()
    private val routeId = UUID.randomUUID()
    private val executable = Path.of("/protected/sing-box.exe").toAbsolutePath().normalize()

    @Test
    fun `pipe loss terminates the registered child while route protection is active`() {
        val events = mutableListOf<String>()
        var alive = true
        val identity = WindowsDirectClassifierIdentity(
            inspect = { WindowsDirectProcessFacts(123, Instant.EPOCH, executable) },
            isPinnedImage = { true },
            hold = { _, _, _ ->
                object : WindowsDirectProcessGuard {
                    override fun hasExited() = !alive
                    override fun terminate() {
                        events += "terminate"
                        alive = false
                    }
                    override fun close() {
                        events += "process-close"
                    }
                }
            },
        )
        val registry = WindowsDirectClassifierRegistry(
            stage = { _, _ -> WindowsStagedClassifierRuntime(executable, executable.parent) { events += "remove" } },
            register = identity::register,
            runtimeInUse = { alive },
        )
        val routes = object : RouteConfigurator {
            override fun activate(plan: RoutePlan) = AutoCloseable { events += "route-close" }
        }
        val journal = object : WindowsNetworkLeaseJournal {
            override fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan) = Unit
            override fun markActive(leaseId: UUID) = Unit
            override fun clear(leaseId: UUID) = Unit
        }
        val service = WindowsNetworkLeaseService(routes, journal, classifierRegistry = registry)
        service.directOperations.prepare(owner, classifierId)
        awaitState(service, WindowsDirectClassifierState.READY)
        assertThrows(IllegalArgumentException::class.java) {
            service.directOperations.state(owner.copy(processId = 124), classifierId)
        }
        service.directOperations.register(owner, classifierId, 333)
        awaitState(service, WindowsDirectClassifierState.REGISTERED)
        service.start(
            owner,
            routeId,
            RoutePlan(
                "ozero-test", fwmark = null, tunnelRoutes = listOf("0.0.0.0/0"),
                bypassRoutes = listOf("198.51.100.1/32"),
            ),
        )
        assertThrows(IllegalStateException::class.java) { service.directOperations.stopClassifier(owner, classifierId) }
        service.releaseAfterPipeDisconnect(owner)
        assertEquals(listOf("terminate", "process-close", "remove", "route-close"), events)
    }

    private fun awaitState(service: WindowsNetworkLeaseService, expected: WindowsDirectClassifierState) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline && service.directOperations.state(owner, classifierId) != expected) {
            Thread.sleep(5)
        }
        assertEquals(expected, service.directOperations.state(owner, classifierId))
    }
}
