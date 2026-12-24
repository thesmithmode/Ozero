package ru.ozero.desktop.vpn.core

import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopProxyConnectionDisconnectRetryTest {
    @Test
    fun `disconnect during startup retries engine shutdown after the controller has stopped`() {
        val controller = RetryController()
        val engine = RetryEngine().apply { closeFailures = 1 }
        val connection = newConnection(controller)
        controller.beforeStartupReturns = connection::disconnect
        try {
            val result = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST)).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopProxyConnection.StartOutcome.Failed)
            assertFalse((result as DesktopProxyConnection.StartOutcome.Failed).cleanupComplete)
            assertEquals(engine.id, connection.snapshot().engineId)
            assertEquals(DesktopVpnController.State.STOPPED, controller.currentState)
            assertEquals(1, engine.closeCalls.get())
            connection.disconnect()
            controller.awaitStopCalls(2)
            awaitDisconnectCompletion(connection)
            assertEquals(2, engine.closeCalls.get())
            assertEquals(null, connection.snapshot().engineId)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `disconnect retries controller and engine cleanup while retaining ownership`() {
        val controller = RetryController()
        val engine = RetryEngine().apply { closeFailures = 1 }
        val connection = newConnection(controller)

        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                    .get(5, TimeUnit.SECONDS),
            )
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())

            controller.enqueueStop(DesktopVpnController.State.FAILED)
            connection.disconnect()
            controller.awaitStopCalls(1)
            awaitDisconnectCompletion(connection)

            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals("retry-engine", connection.snapshot().engineId)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("повторить очистку"))
            assertEquals(0, engine.closeCalls.get())

            controller.enqueueStop(DesktopVpnController.State.STOPPED)
            connection.disconnect()
            controller.awaitStopCalls(2)
            awaitDisconnectCompletion(connection)

            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            assertEquals("retry-engine", connection.snapshot().engineId)
            assertEquals(1, engine.closeCalls.get())

            controller.enqueueStop(DesktopVpnController.State.STOPPED)
            connection.disconnect()
            controller.awaitStopCalls(3)
            awaitDisconnectCompletion(connection)

            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().engineId)
            assertEquals(2, engine.closeCalls.get())
            assertTrue(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `disconnect exception preserves engine for a later cleanup attempt`() {
        val controller = RetryController()
        val engine = RetryEngine()
        val connection = newConnection(controller)

        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                    .get(5, TimeUnit.SECONDS),
            )

            controller.enqueueFailure(IllegalStateException("route cleanup detail"))
            connection.disconnect()
            controller.awaitStopCalls(1)
            awaitDisconnectCompletion(connection)

            assertEquals("retry-engine", connection.snapshot().engineId)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("повторить очистку"))
            assertFalse(connection.snapshot().errorMessage.orEmpty().contains("route cleanup detail"))
            assertEquals(0, engine.closeCalls.get())

            controller.enqueueStop(DesktopVpnController.State.STOPPED)
            connection.disconnect()
            controller.awaitStopCalls(2)
            awaitDisconnectCompletion(connection)

            assertEquals(null, connection.snapshot().engineId)
            assertTrue(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `ordinary engine retirement stays pending until the exact owner is released`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = RetryController()
        val engine = RetryEngine().apply {
            beforeClose = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val connection = newConnection(controller)
        try {
            assertEquals(
                DesktopProxyConnection.StartOutcome.Started,
                connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST)).get(5, TimeUnit.SECONDS),
            )
            connection.disconnect()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val pending = connection.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, controller.currentState)
            assertEquals(DesktopVpnController.State.STOPPING, pending.state)
            assertTrue(pending.operationPending && pending.disconnecting)
            assertEquals(engine.id, pending.engineId)
            release.countDown()
            awaitDisconnectCompletion(connection)
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(null, connection.snapshot().engineId)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    private fun newConnection(controller: RetryController) = DesktopProxyConnection(
        controller = controller,
        tunnelConfig = HevSocksTunnelConfig(),
        privilegedProvider = HevPrivilegedProvider { error("Unexpected privileged startup") },
    )

    private fun awaitDisconnectCompletion(connection: DesktopProxyConnection) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (connection.snapshot().disconnecting && System.nanoTime() < deadline) {
            Thread.yield()
        }
        assertFalse(connection.snapshot().disconnecting, "Disconnect operation did not complete")
    }

    private companion object {
        const val UPSTREAM_HOST = "192.0.2.1"
    }

    private class RetryController : DesktopProxyRuntimeController {
        var beforeStartupReturns: () -> Unit = {}

        @Volatile
        override var currentState = DesktopVpnController.State.STOPPED
        private val stopCalls = AtomicInteger()
        private val stopResults = ArrayDeque<Any>()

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
            currentState = DesktopVpnController.State.ACTIVE_UNVERIFIED
            beforeStartupReturns()
            return currentState
        }

        override fun stop(): DesktopVpnController.State {
            stopCalls.incrementAndGet()
            val result = synchronized(stopResults) {
                if (stopResults.isEmpty()) DesktopVpnController.State.STOPPED else stopResults.removeFirst()
            }
            if (result is Throwable) throw result
            return (result as DesktopVpnController.State).also { currentState = it }
        }

        fun enqueueStop(state: DesktopVpnController.State) = synchronized(stopResults) {
            stopResults.addLast(state)
        }

        fun enqueueFailure(failure: Throwable) = synchronized(stopResults) {
            stopResults.addLast(failure)
        }

        fun awaitStopCalls(count: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (stopCalls.get() < count && System.nanoTime() < deadline) {
                Thread.yield()
            }
            assertTrue(stopCalls.get() >= count, "Controller stop was not called $count times")
        }
    }

    private class RetryEngine : DesktopProxyEngine, AutoCloseable {
        override val id = "retry-engine"
        val closeCalls = AtomicInteger()
        var closeFailures = 0
        var beforeClose: () -> Unit = {}

        @Volatile
        var closed = false

        override fun start(configJson: String): ProxyEngineSession = error("Unexpected proxy startup")

        override fun close() {
            beforeClose()
            closeCalls.incrementAndGet()
            if (closeFailures > 0) {
                closeFailures -= 1
                throw IllegalStateException("engine close detail")
            }
            closed = true
        }
    }
}
