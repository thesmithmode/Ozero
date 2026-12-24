package ru.ozero.desktop.engines.singbox

import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyRuntimeController
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.RoutePlan

class SingboxDesktopConnectionCleanupRetryTest {
    @Test
    fun `engine and session remain owned until controller stop succeeds`() {
        val sessionCloseAttempts = AtomicInteger()
        val engineCloseAttempts = AtomicInteger()
        val engine = FakeEngine(sessionCloseAttempts, engineCloseAttempts)
        val controller = FakeController(stopFailures = 1)
        val connection = connection(controller, engine)

        try {
            assertEquals(
                DesktopEngineStartOutcome.Started,
                connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS),
            )

            assertFalse(connection.stopAndClose())
            assertSame(controller.stopFailure, connection.snapshot().diagnosticFailure)
            assertEquals(0, sessionCloseAttempts.get())
            assertEquals(0, engineCloseAttempts.get())
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, connection.snapshot().state)

            assertTrue(connection.stopAndClose())
            assertEquals(1, sessionCloseAttempts.get())
            assertEquals(1, engineCloseAttempts.get())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertNull(connection.snapshot().diagnosticFailure)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `engine close failure retains ownership for a later close retry`() {
        val sessionCloseAttempts = AtomicInteger()
        val engineCloseAttempts = AtomicInteger()
        val engine = FakeEngine(sessionCloseAttempts, engineCloseAttempts, closeFailures = 1)
        val controller = FakeController()
        val connection = connection(controller, engine)

        try {
            assertEquals(
                DesktopEngineStartOutcome.Started,
                connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS),
            )

            assertFalse(connection.stopAndClose())
            assertEquals(1, sessionCloseAttempts.get())
            assertEquals(1, engineCloseAttempts.get())
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)

            assertTrue(connection.stopAndClose())
            assertEquals(1, sessionCloseAttempts.get())
            assertEquals(2, engineCloseAttempts.get())
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            connection.stopAndClose()
        }
    }

    @Test
    fun `successful disconnect remains STOPPING while the exact engine is still being retired`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = FakeEngine(AtomicInteger(), AtomicInteger(), beforeClose = {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        })
        val controller = FakeController()
        val connection = connection(controller, engine)
        try {
            assertEquals(
                DesktopEngineStartOutcome.Started,
                connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS),
            )
            connection.disconnect()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val pending = connection.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, controller.currentState)
            assertEquals(DesktopVpnController.State.STOPPING, pending.state)
            assertTrue(pending.operationPending && pending.disconnecting)
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (connection.snapshot().operationPending && System.nanoTime() < deadline) Thread.yield()
            assertFalse(connection.snapshot().operationPending)
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        } finally {
            release.countDown()
            connection.stopAndClose()
        }
    }

    private fun connection(controller: FakeController, engine: FakeEngine) =
        SingboxDesktopConnection(controller) { engine }

    private fun profile() = SingboxDesktopProfile.parse(
        """
            {
              "inbounds": [{"type": "socks", "listen": "127.0.0.1", "listen_port": 1080}],
              "outbounds": [{"type": "socks", "server": "198.51.100.11", "server_port": 1080}]
            }
        """.trimIndent(),
    )

    private class FakeEngine(
        private val sessionCloseAttempts: AtomicInteger,
        private val engineCloseAttempts: AtomicInteger,
        private val closeFailures: Int = 0,
        private val beforeClose: () -> Unit = {},
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"

        override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080) {
            sessionCloseAttempts.incrementAndGet()
        }

        override fun close() {
            beforeClose()
            if (engineCloseAttempts.incrementAndGet() <= closeFailures) {
                error("bundled engine cleanup failed")
            }
        }
    }

    private class FakeController(
        stopFailures: Int = 0,
    ) : DesktopProxyRuntimeController {
        override var currentState = DesktopVpnController.State.STOPPED
            private set

        val stopFailure = java.io.IOException("controlled stop failure")
        override var currentFailure: Throwable? = null
            private set
        private var session: ProxyEngineSession? = null
        private val stopFailuresRemaining = AtomicInteger(stopFailures)

        override fun markVerified(): Boolean {
            if (currentState != DesktopVpnController.State.ACTIVE_UNVERIFIED) return false
            currentState = DesktopVpnController.State.VERIFIED
            return true
        }

        override fun connect(
            engine: DesktopProxyEngine,
            configJson: String,
            tunnelConfig: HevSocksTunnelConfig,
            routePlan: RoutePlan,
            privilegedProvider: HevPrivilegedProvider,
        ): DesktopVpnController.State {
            currentState = DesktopVpnController.State.STARTING
            session = engine.start(configJson)
            return DesktopVpnController.State.ACTIVE_UNVERIFIED.also { currentState = it }
        }

        override fun stop(): DesktopVpnController.State {
            if (stopFailuresRemaining.getAndUpdate { it.coerceAtLeast(0) - 1 } > 0) {
                currentFailure = stopFailure
                return currentState
            }
            currentFailure = null
            session?.close()
            session = null
            return DesktopVpnController.State.STOPPED.also { currentState = it }
        }
    }
}
