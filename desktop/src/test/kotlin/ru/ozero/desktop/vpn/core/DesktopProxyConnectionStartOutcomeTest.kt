package ru.ozero.desktop.vpn.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.RoutePlan
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch

class DesktopProxyConnectionStartOutcomeTest {
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `cancellation queued from a failed start callback interrupts the next start before publication`(
        useDisconnect: Boolean,
    ) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = FakeController().apply {
            connectFailure = IllegalStateException()
            connectBarrier = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val engine = FakeEngine()
        var interrupted = false
        newConnection(controller).use { connection ->
            val initial = connection.connectWithOutcome(FakeEngine(), "{}", listOf(UPSTREAM_HOST))
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val retry = initial.thenCompose {
                controller.connectFailure = null
                controller.connectBarrier = { interrupted = Thread.interrupted() }
                val next = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                if (useDisconnect) connection.disconnect() else check(connection.cancelConnect())
                next
            }
            release.countDown()
            assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, retry.get(5, TimeUnit.SECONDS))
            assertTrue(interrupted)
            assertTrue(engine.closed)
            assertFalse(connection.snapshot().operationPending)
        }
    }

    @Test
    fun `controller losing its active state before publication rejects startup`() {
        val controller = FakeController().apply { afterConnect = DesktopVpnController.State.FAILED }
        val engine = FakeEngine()
        newConnection(controller).use { connection ->
            val outcome = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(outcome.cleanupComplete)
            assertTrue(outcome.failure is IllegalStateException)
            assertTrue(engine.closed)
            assertFalse(connection.markVerified())
        }
    }

    @Test
    fun `stop result alone cannot release a proxy if the current controller state still needs cleanup`() {
        val controller = FakeController().apply {
            connectFailure = IllegalStateException()
            afterStop = DesktopVpnController.State.FAILED
        }
        val engine = FakeEngine()
        newConnection(controller).use { connection ->
            val outcome = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertFalse(outcome.cleanupComplete)
            assertFalse(engine.closed)
            controller.afterStop = null
            controller.currentState = DesktopVpnController.State.STOPPED
            assertEquals(DesktopVpnController.State.FAILED, connection.snapshot().state)
            val rejected = connection.connectWithOutcome(FakeEngine(), "{}", listOf(UPSTREAM_HOST))
            assertEquals(DesktopProxyConnection.StartOutcome.Rejected, rejected.get(5, TimeUnit.SECONDS))
            connection.disconnect()
        }
        assertTrue(engine.closed)
    }

    @Test
    fun `idle and repeated disconnect requests do not enqueue redundant controller stops`() {
        val controller = FakeController()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stops = java.util.concurrent.atomic.AtomicInteger()
        controller.stopBarrier = {
            if (stops.incrementAndGet() == 1) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val engine = FakeEngine()
        newConnection(controller).use { connection ->
            connection.disconnect()
            assertFalse(connection.snapshot().operationPending)
            val outcome = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
            assertEquals(DesktopProxyConnection.StartOutcome.Started, outcome.get(5, TimeUnit.SECONDS))
            connection.disconnect()
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(connection.snapshot().disconnecting)
                connection.disconnect()
                assertFalse(engine.closed)
            } finally {
                release.countDown()
            }
        }
        assertEquals(2, stops.get())
        assertTrue(engine.closed)
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `platform provider selection and missing diagnostics use the corresponding host fallback`() {
        val original = System.getProperty("os.name")
        try {
            for ((host, detail) in listOf(
                "Linux" to "права доступа к TUN.",
                "Windows 11" to "права доступа.",
            )) {
                System.setProperty("os.name", host)
                val controller = FakeController().apply { connectFailure = IllegalStateException() }
                DesktopProxyConnection(controller = controller).use { connection ->
                    val failure = connection.connectWithOutcome(FakeEngine(), "{}", listOf(UPSTREAM_HOST))
                        .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
                    assertTrue(failure.message.endsWith(detail), failure.message)
                }
            }
            System.setProperty("os.name", "Other")
            assertThrows(UnsupportedOperationException::class.java) {
                DesktopProxyConnection(controller = FakeController())
            }
            newConnection(FakeController()).use { connection ->
                val failure = connection.connectWithOutcome(FakeEngine(), "{}", listOf(UPSTREAM_HOST))
                    .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
                assertTrue(failure.failure is ru.ozero.desktop.vpn.routing.RouteConfigurationException)
                assertEquals(
                    "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале.",
                    failure.message,
                )
            }
        } finally {
            if (original == null) System.clearProperty("os.name") else System.setProperty("os.name", original)
        }
    }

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

    @ParameterizedTest
    @CsvSource("ready,ok", "ready,failed", "ready,throws", "failed,ok", "failed,failed", "failed,throws")
    fun `disconnect while startup completes retains the owner exactly when cancellation cleanup fails`(
        publication: String,
        cleanup: String,
    ) {
        val entered = CountDownLatch(1)
        val engine = FakeEngine()
        val controller = FakeController().apply {
            connectBarrier = {
                entered.countDown()
                try {
                    check(CountDownLatch(1).await(5, TimeUnit.SECONDS))
                } catch (_: InterruptedException) {
                    require(publication != "failed")
                }
            }
            if (cleanup == "failed") stopState = DesktopVpnController.State.FAILED
            if (cleanup == "throws") stopFailure = IllegalStateException()
        }
        val connection = newConnection(controller)
        try {
            val attempt = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST), ipv6Enabled = false)
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            assertTrue(connection.snapshot().operationPending)
            assertFalse(connection.connect(FakeEngine(), "{}", emptyList()))
            connection.disconnect()

            val result = attempt.get(5, TimeUnit.SECONDS)
            val snapshot = connection.snapshot()
            assertFalse(snapshot.operationPending)
            assertFalse(connection.cancelConnect())
            assertEquals(cleanup == "ok", engine.closed)
            if (cleanup == "ok") {
                assertEquals(DesktopProxyConnection.StartOutcome.Cancelled, result)
                assertEquals(null, snapshot.engineId)
                assertEquals(null, snapshot.diagnosticFailure)
                assertEquals(null, snapshot.errorMessage)
            } else {
                val failure = result as DesktopProxyConnection.StartOutcome.Failed
                assertFalse(failure.cleanupComplete)
                assertEquals(engine.id, snapshot.engineId)
                assertEquals(failure.failure, snapshot.diagnosticFailure)
                assertTrue(failure.message.contains("повторить очистку"))
                assertFalse(connection.stopAndClose())
                assertFalse(engine.closed)
            }
        } finally {
            controller.stopState = DesktopVpnController.State.STOPPED
            controller.stopFailure = null
            assertTrue(connection.stopAndClose())
        }
        assertTrue(engine.closed)
        assertFalse(connection.markVerified())
        assertFalse(connection.connect(engine, "{}", emptyList()))
        connection.disconnect()
        connection.close()
    }

    @Test
    fun `closing during an admitted asynchronous start interrupts startup before final controller stop`() {
        val entered = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val controller = FakeController().apply {
            connectBarrier = {
                entered.countDown()
                try {
                    check(CountDownLatch(1).await(5, TimeUnit.SECONDS))
                } catch (failure: InterruptedException) {
                    interrupted.countDown()
                    throw failure
                }
            }
        }
        val engine = FakeEngine()
        val connection = newConnection(controller)
        connection.use {
            assertTrue(it.connect(engine, "{}", listOf(UPSTREAM_HOST)))
            assertTrue(entered.await(3, TimeUnit.SECONDS))
        }
        assertEquals(0L, interrupted.count)
        assertTrue(engine.closed)
        assertEquals(DesktopVpnController.State.STOPPED, connection.snapshot().state)
        assertFalse(connection.snapshot().operationPending)
    }

    @Test
    fun `interrupted close restores caller interruption and allows a second shutdown attempt`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val controller = FakeController().apply {
            stopBarrier = {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val connection = newConnection(controller)
        try {
            Thread.currentThread().interrupt()
            assertFalse(connection.stopAndClose())
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
            release.countDown()
        }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        assertTrue(connection.stopAndClose())
    }

    @ParameterizedTest
    @ValueSource(strings = ["unsupported", "invalid", "stale"])
    fun `startup error mapping never reports a controller that returned an inactive state as ready`(kind: String) {
        val controller = FakeController().apply {
            when (kind) {
                "unsupported" -> connectFailure = UnsupportedOperationException()
                "invalid" -> connectFailure = IllegalArgumentException()
                else -> publishedState = DesktopVpnController.State.STOPPED
            }
        }
        val engine = FakeEngine()
        newConnection(controller).use { connection ->
            val failure = connection.connectWithOutcome(engine, "{}", listOf(UPSTREAM_HOST))
                .get(5, TimeUnit.SECONDS) as DesktopProxyConnection.StartOutcome.Failed
            assertTrue(failure.cleanupComplete)
            assertTrue(engine.closed)
            assertEquals(failure.failure, connection.snapshot().diagnosticFailure)
            when (kind) {
                "unsupported" -> assertEquals("Подключение на этой платформе недоступно.", failure.message)
                "invalid" -> assertEquals("Параметры VPN-движка недопустимы.", failure.message)
                else -> assertTrue(failure.failure is IllegalStateException)
            }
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
        var stopFailure: Throwable? = null
        var stopBarrier: (() -> Unit)? = null
        var publishedState = DesktopVpnController.State.ACTIVE_UNVERIFIED
        var afterConnect: DesktopVpnController.State? = null
        var afterStop: DesktopVpnController.State? = null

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
            currentState = afterConnect ?: publishedState
            return publishedState
        }

        override fun stop(): DesktopVpnController.State {
            stopBarrier?.invoke()
            stopFailure?.let { throw it }
            currentState = afterStop ?: stopState
            return stopState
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
