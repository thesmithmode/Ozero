package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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

/** Exercises lifecycle edges through fakes; no tunnel, helper, or network is started. */
class SingboxDesktopConnectionLifecycleCoverageMatrixTest {
    @Test
    fun `cancel after controller activation stops and releases the owned engine`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = MatrixEngine(entered, release)
        val controller = MatrixController()
        val connection = connection(controller, engine)

        try {
            val attempt = connection.connectWithOutcome(profile())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(DesktopEngineStartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertFalse(connection.snapshot().operationPending)
            assertNull(connection.snapshot().errorMessage)
            assertEquals(1, engine.sessionCloseCount.get())
            assertEquals(1, engine.engineCloseCount.get())
            assertFalse(connection.cancelConnect())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel whose stop fails retains cleanup and succeeds on disconnect retry`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = MatrixEngine(entered, release)
        val controller = MatrixController(stopFailures = 1)
        val connection = connection(controller, engine)

        try {
            val attempt = connection.connectWithOutcome(profile())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(connection.cancelConnect())
            release.countDown()

            val result = attempt.get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertFalse((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
            assertEquals(DesktopVpnController.State.ACTIVE_UNVERIFIED, connection.snapshot().state)
            assertEquals(0, engine.sessionCloseCount.get())
            assertEquals(0, engine.engineCloseCount.get())

            connection.disconnect()
            await { !connection.snapshot().operationPending }
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(1, engine.sessionCloseCount.get())
            assertEquals(1, engine.engineCloseCount.get())
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `connect rejection and verification calls do not disturb active operation`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = MatrixEngine(entered, release)
        val controller = MatrixController()
        val connection = connection(controller, engine)

        try {
            assertFalse(connection.markVerified())
            val first = connection.connectWithOutcome(profile())
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopEngineStartOutcome.Rejected, connection.connectWithOutcome(profile()).get())
            release.countDown()

            assertEquals(DesktopEngineStartOutcome.Started, first.get(5, TimeUnit.SECONDS))
            assertFalse(connection.cancelConnect())
            assertTrue(connection.markVerified())
            assertFalse(connection.markVerified())
            assertEquals(DesktopVpnController.State.VERIFIED, connection.snapshot().state)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `unexpected controller startup state becomes a cleaned startup failure`() {
        val engine = MatrixEngine()
        val controller = MatrixController(returnUnexpectedState = true)
        val connection = connection(controller, engine)

        try {
            val result = connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS)
            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
            assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
            assertEquals(1, engine.sessionCloseCount.get())
            assertEquals(1, engine.engineCloseCount.get())
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    private fun connection(controller: MatrixController, engine: MatrixEngine) =
        SingboxDesktopConnection(controller).apply { engineFactoryOverride = { engine } }

    private fun profile() = SingboxDesktopProfile.parse(
        """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],"outbounds":[{"type":"socks","server":"198.51.100.7","server_port":1080}]}""",
    )

    private fun await(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!predicate()) {
            check(System.nanoTime() < deadline) { "Connection did not reach the expected lifecycle state" }
            Thread.sleep(5)
        }
    }

    private class MatrixEngine(
        private val entered: CountDownLatch? = null,
        private val release: CountDownLatch? = null,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"
        val sessionCloseCount = AtomicInteger()
        val engineCloseCount = AtomicInteger()

        override fun start(configJson: String): ProxyEngineSession {
            entered?.countDown()
            check(release?.await(5, TimeUnit.SECONDS) != false)
            return ProxyEngineSession("127.0.0.1", 1080) { sessionCloseCount.incrementAndGet() }
        }

        override fun close() {
            engineCloseCount.incrementAndGet()
        }
    }

    private class MatrixController(
        private val stopFailures: Int = 0,
        private val returnUnexpectedState: Boolean = false,
    ) : DesktopProxyRuntimeController {
        override var currentState = DesktopVpnController.State.STOPPED
            private set
        private var stopsFailed = 0
        private var session: ProxyEngineSession? = null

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
            return if (returnUnexpectedState) {
                DesktopVpnController.State.VERIFIED.also { currentState = it }
            } else {
                DesktopVpnController.State.ACTIVE_UNVERIFIED.also { currentState = it }
            }
        }

        override fun stop(): DesktopVpnController.State {
            if (stopsFailed < stopFailures) {
                stopsFailed++
                return currentState
            }
            session?.close()
            session = null
            return DesktopVpnController.State.STOPPED.also { currentState = it }
        }
    }
}
