package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

class DesktopProxyConnectionStartOutcomeTest {
    @Test
    fun `successful start reports active and later runtime failure does not change the outcome`() {
        val controller = FakeController()
        val engine = FakeEngine()
        val connection = newConnection(controller)

        try {
            val result = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS)

            assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
            controller.currentState = DesktopVpnController.State.FAILED
            assertEquals(DesktopProxyConnection.StartOutcome.Started, result)
        } finally {
            assertTrue(connection.stopAndClose())
        }
        assertTrue(engine.closed)
    }

    @Test
    fun `failed start reports complete cleanup when engine close succeeds`() {
        val controller = FakeController().apply {
            connectFailure = IllegalStateException("untrusted detail")
        }
        val engine = FakeEngine()
        val connection = newConnection(controller)

        try {
            val result = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS)

            val failure = result as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failure.cleanupComplete)
            assertEquals("untrusted detail", failure.failure?.message)
            assertTrue(engine.closed)
            assertFalse(failure.message.contains("untrusted detail"))
            assertFalse(connection.snapshot().operationPending)
            assertEquals("untrusted detail", connection.snapshot().diagnosticFailure?.message)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed start with retained controller cleanup remains incomplete`() {
        val controller = FakeController().apply {
            connectFailure = IllegalStateException("startup failed")
            stopState = DesktopVpnController.State.FAILED
        }
        val engine = FakeEngine()
        val connection = newConnection(controller)

        try {
            val result = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS)

            val failure = result as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(failure.cleanupComplete)
            assertFalse(engine.closed)
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
        } finally {
            controller.stopState = DesktopVpnController.State.STOPPED
            assertTrue(connection.stopAndClose())
        }
        assertTrue(engine.closed)
    }

    @Test
    fun `failed engine close reports incomplete cleanup and remains retryable`() {
        val controller = FakeController().apply {
            connectFailure = IllegalStateException("startup failed")
        }
        val engine = FakeEngine().apply { failClose = true }
        val connection = newConnection(controller)

        try {
            val result = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS)

            val failure = result as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(failure.cleanupComplete)
            assertFalse(engine.closed)
        } finally {
            engine.failClose = false
            assertTrue(connection.stopAndClose())
        }
        assertTrue(engine.closed)
    }

    @Test
    fun `rejected attempt does not transfer engine ownership`() {
        val controller = FakeController().apply {
            currentState = DesktopVpnController.State.ACTIVE_UNVERIFIED
        }
        val engine = FakeEngine()
        val connection = newConnection(controller)

        try {
            val result = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(1, TimeUnit.SECONDS)

            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, result)
            assertFalse(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel during connect stops the session and releases engine without an error`() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val controller = FakeController().apply {
            connectBarrier = {
                entered.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (failure: InterruptedException) {
                    interrupted.countDown()
                    throw failure
                }
            }
        }
        val engine = FakeEngine()
        val connection = newConnection(controller)

        try {
            val attempt = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            assertTrue(interrupted.await(1, TimeUnit.SECONDS))

            assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = connection.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertEquals(null, snapshot.errorMessage)
            assertEquals(null, snapshot.diagnosticFailure)
            assertTrue(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `verification is rejected until the connection publishes its startup outcome`() {
        val controller = FakeController()
        val connection = newConnection(controller)
        var accepted = false
        controller.connectBarrier = {
            controller.currentState = DesktopVpnController.State.ACTIVE_UNVERIFIED
            accepted = connection.markVerified()
        }

        try {
            val outcome = connection.connectWithOutcome(FakeEngine(), "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS)
            assertFalse(accepted)
            assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome)
            assertTrue(connection.markVerified())
            assertEquals(DesktopVpnController.State.VERIFIED, connection.snapshot().state)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun newConnection(controller: FakeController) = DesktopProxyConnection(
        controller = controller,
        tunnelConfig = HevSocksTunnelConfig(),
        privilegedProvider = HevPrivilegedProvider { error("Unexpected privileged startup") },
    )

    private companion object {
        const val UPSTREAM_HOST = "192.0.2.1"
    }

    private class FakeController : DesktopProxyRuntimeController {
        override var currentState = DesktopVpnController.State.STOPPED
        var connectFailure: Throwable? = null
        var connectBarrier: (() -> Unit)? = null
        var stopState = DesktopVpnController.State.STOPPED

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
            connectBarrier?.invoke()
            connectFailure?.let {
                currentState = DesktopVpnController.State.FAILED
                throw it
            }
            currentState = DesktopVpnController.State.ACTIVE_UNVERIFIED
            return currentState
        }

        override fun stop(): DesktopVpnController.State {
            currentState = stopState
            return currentState
        }
    }

    private class FakeEngine : DesktopProxyEngine, AutoCloseable {
        override val id: String = "fake"
        var closed = false
        var failClose = false

        override fun start(configJson: String): ProxyEngineSession = error("Unexpected proxy startup")

        override fun close() {
            if (failClose) throw IllegalStateException("close failed")
            closed = true
        }
    }
}
