package ru.ozero.desktop.vpn.core

import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopProxyConnectionSettingsRecoveryTest {
    @Test
    fun `retry applies new network settings after failed startup and releases the previous engine`() {
        val controller = RecordingController()
        val first = RecordingEngine("first")
        val second = RecordingEngine("second")
        val connection = DesktopProxyConnection(
            controller = controller,
            tunnelConfig = HevSocksTunnelConfig(),
            privilegedProvider = HevPrivilegedProvider { error("Unexpected privileged startup") },
        )

        try {
            val failure = connection.connectWithOutcome(
                first,
                """{"profile":"first"}""",
                listOf("192.0.2.1", "2001:db8::1"),
                bypassLan = false,
                ipv6Enabled = true,
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failure.cleanupComplete)
            assertEquals(1, first.closeCalls)
            assertNull(connection.snapshot().engineId)
            val initial = controller.requests.single()
            assertSame(first, initial.engine)
            assertEquals("""{"profile":"first"}""", initial.config)
            assertEquals("fc00::1", initial.tunnel.ipv6Address)
            assertFalse(initial.plan.bypassLan)
            assertTrue(initial.plan.tunnelRoutes.containsAll(listOf("::/1", "8000::/1")))
            assertEquals(setOf("192.0.2.1/32", "2001:db8::1/128"), initial.plan.bypassRoutes.toSet())

            val result = connection.connectWithOutcome(
                second,
                """{"profile":"second"}""",
                listOf("192.0.2.2"),
                bypassLan = true,
                ipv6Enabled = false,
            ).get(5, TimeUnit.SECONDS)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
            assertEquals(2, controller.requests.size)
            val retry = controller.requests.last()
            assertSame(second, retry.engine)
            assertEquals("""{"profile":"second"}""", retry.config)
            assertNull(retry.tunnel.ipv6Address)
            assertEquals(listOf("198.18.0.1/32"), retry.plan.addresses)
            assertTrue(retry.plan.bypassLan)
            assertFalse(retry.plan.tunnelRoutes.any { ':' in it })
            assertEquals(listOf("192.0.2.2/32"), retry.plan.bypassRoutes)
            assertEquals(0, second.closeCalls)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, first.closeCalls)
        assertEquals(1, second.closeCalls)
    }

    @Test
    fun `invalid IPv6 upstream is cleaned before a valid retry reaches the controller`() {
        val controller = RecordingController().apply { failNext = false }
        val rejected = RecordingEngine("rejected")
        val accepted = RecordingEngine("accepted")
        val connection = DesktopProxyConnection(
            controller = controller,
            tunnelConfig = HevSocksTunnelConfig(),
            privilegedProvider = HevPrivilegedProvider { error("Unexpected privileged startup") },
        )

        try {
            val failure = connection.connectWithOutcome(
                rejected,
                "{}",
                listOf("2001:db8::2"),
                ipv6Enabled = false,
            ).get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failure.cleanupComplete)
            assertTrue(controller.requests.isEmpty())
            assertEquals(1, rejected.closeCalls)
            assertNull(connection.snapshot().engineId)

            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                connection.connectWithOutcome(accepted, "{}", listOf("192.0.2.3"), ipv6Enabled = false)
                    .get(5, TimeUnit.SECONDS),
            )
            assertEquals(listOf("192.0.2.3/32"), controller.requests.single().plan.bypassRoutes)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertEquals(1, accepted.closeCalls)
    }

    private data class Request(
        val engine: DesktopProxyEngine,
        val config: String,
        val tunnel: HevSocksTunnelConfig,
        val plan: RoutePlan,
    )

    private class RecordingController : DesktopProxyRuntimeController {
        @Volatile
        override var currentState = DesktopVpnController.State.STOPPED
        val requests = mutableListOf<Request>()
        var failNext = true

        override fun markVerified(): Boolean = false

        override fun connect(
            engine: DesktopProxyEngine,
            configJson: String,
            tunnelConfig: HevSocksTunnelConfig,
            routePlan: RoutePlan,
            privilegedProvider: HevPrivilegedProvider,
        ): DesktopVpnController.State {
            requests += Request(engine, configJson, tunnelConfig, routePlan)
            if (failNext) {
                failNext = false
                currentState = DesktopVpnController.State.FAILED
                throw IllegalStateException("Simulated route startup failure")
            }
            currentState = DesktopVpnController.State.ACTIVE_UNVERIFIED
            return currentState
        }

        override fun stop(): DesktopVpnController.State {
            currentState = DesktopVpnController.State.STOPPED
            return currentState
        }
    }

    private class RecordingEngine(override val id: String) : DesktopProxyEngine, AutoCloseable {
        var closeCalls = 0

        override fun start(configJson: String): ProxyEngineSession = error("Unexpected engine startup")

        override fun close() {
            closeCalls++
        }
    }
}
