package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyRuntimeController
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.LinuxHelperDependency
import ru.ozero.desktop.vpn.routing.RoutePlan

class BundledSingboxRuntimeCancellationTest {
    @Test
    fun `failed startup keeps primary diagnostic after successful cleanup`() {
        val failure = IllegalStateException("synthetic sing-box startup failure")
        val engine = ImmediateFailureEngine(failure)
        val connection = SingboxDesktopConnection(BlockingController()) { engine }
        val profile = SingboxDesktopProfile.parse(
            """
                {
                  "inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
                  "outbounds":[{"type":"socks","server":"127.0.0.1","server_port":1080}]
                }
            """.trimIndent(),
        )

        try {
            val result = connection.connectWithOutcome(profile).get(5, TimeUnit.SECONDS)

            assertTrue(result is DesktopEngineStartOutcome.Failed)
            assertTrue((result as DesktopEngineStartOutcome.Failed).cleanupComplete)
            assertSame(failure, connection.snapshot().diagnosticFailure)
            assertTrue(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed startup preserves structured Linux routing policy failure`() {
        val helperMessage = "Обнаружено раннее правило маршрутизации без подтверждённого активного VPN."
        val failure = IOException(
            "Could not start the Linux HEV tunnel",
            LinuxHelperBrokerException(
                message = helperMessage,
                errorCode = "ROUTING_POLICY_UNVERIFIED",
            ),
        )
        val engine = StaticSessionEngine()
        val connection = SingboxDesktopConnection(BlockingController(failure)) { engine }

        try {
            val result = connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS)

            assertEquals(
                DesktopEngineStartOutcome.Failed(
                    cleanupComplete = true,
                    message = helperMessage,
                    errorCode = "ROUTING_POLICY_UNVERIFIED",
                ),
                result,
            )
            assertEquals(helperMessage, connection.snapshot().errorMessage)
            assertSame(failure, connection.snapshot().diagnosticFailure)
            assertTrue(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `failed startup preserves Linux route conflict metadata`() {
        val helperMessage = "Обнаружен конфликт сетевых маршрутов через foreign0."
        val failure = IOException(
            "Could not start the Linux HEV tunnel",
            LinuxHelperBrokerException(
                message = helperMessage,
                errorCode = "ROUTE_CONFLICT",
                conflictInterface = "foreign0",
                conflictOwner = "other-vpn",
                handoverManager = "network-manager",
            ),
        )
        val engine = StaticSessionEngine()
        val connection = SingboxDesktopConnection(BlockingController(failure)) { engine }

        try {
            val result = connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS)

            assertEquals(
                DesktopEngineStartOutcome.Failed(
                    cleanupComplete = true,
                    message = helperMessage,
                    errorCode = "ROUTE_CONFLICT",
                    conflictInterface = "foreign0",
                    conflictOwner = "other-vpn",
                    handoverManager = "network-manager",
                ),
                result,
            )
            assertTrue(engine.closed)
        } finally {
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancel during sing-box engine startup returns cancelled and closes engine`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val engine = BlockingFailureEngine(entered, release)
        val connection = SingboxDesktopConnection(BlockingController()) { engine }
        val profile = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],"outbounds":[{"type":"socks","server":"127.0.0.1","server_port":1080}]}""",
        )

        try {
            val attempt = connection.connectWithOutcome(profile)
            assertTrue(
                entered.await(5, TimeUnit.SECONDS),
                "Connection failed before engine startup: ${connection.snapshot()}",
            )
            assertTrue(connection.cancelConnect())
            release.countDown()

            assertEquals(DesktopEngineStartOutcome.Cancelled, attempt.get(5, TimeUnit.SECONDS))
            val snapshot = connection.snapshot()
            assertEquals(DesktopVpnController.State.STOPPED, snapshot.state)
            assertFalse(snapshot.operationPending)
            assertNull(snapshot.errorMessage)
            assertNull(snapshot.diagnosticFailure)
            assertTrue(engine.closed)
        } finally {
            release.countDown()
            assertTrue(connection.stopAndClose())
        }
    }

    @Test
    fun `cancelling startup retains engine until controller confirms cleanup`() {
        for (startupFailure in listOf(null, IOException("internal"))) {
            val engine = StaticSessionEngine()
            lateinit var connection: SingboxDesktopConnection
            connection = SingboxDesktopConnection(BlockingController(startupFailure, refuseStopOnce = true)) {
                check(connection.cancelConnect())
                engine
            }
            connection.use {
                val result = it.connectWithOutcome(profile())
                    .get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                assertFalse(result.cleanupComplete)
                assertTrue(result.message.contains("Отключить"))
                assertFalse(engine.closed)
                if (startupFailure != null) assertSame(startupFailure, it.snapshot().diagnosticFailure)
                val replacement = it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS)
                assertEquals(DesktopEngineStartOutcome.Rejected, replacement)
                assertTrue(it.stopAndClose())
                assertTrue(engine.closed)
                assertEquals(DesktopVpnController.State.STOPPED, it.snapshot().state)
            }
        }
    }

    @Test
    fun `blank helper message retains error code and uses public platform guidance`() {
        val cause = LinuxHelperBrokerException("  ", errorCode = "ROUTE_CONFLICT")
        val failure = IOException("private wrapper", cause)
        SingboxDesktopConnection(BlockingController(failure)) { StaticSessionEngine() }.use {
            val result = it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
            assertEquals("ROUTE_CONFLICT", result.errorCode)
            assertTrue(result.message.isNotBlank())
            assertFalse(result.message.contains("private"))
            assertTrue(result.cleanupComplete)
        }
    }

    @Test
    fun `cancellation preserves failed engine cleanup until retry`() {
        val cleanup = IOException("private cleanup failure")
        var closes = 0
        val engine = object : DesktopProxyEngine, AutoCloseable {
            override val id = "singbox"
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080) {}
            override fun close() {
                if (++closes == 1) throw cleanup
            }
        }
        lateinit var connection: SingboxDesktopConnection
        connection = SingboxDesktopConnection(BlockingController()) {
            check(connection.cancelConnect())
            engine
        }
        connection.use {
            val result = it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertFalse(result.message.contains("private"))
            assertSame(cleanup, it.snapshot().diagnosticFailure)
            assertTrue(it.stopAndClose())
            assertEquals(2, closes)
        }
    }

    @Test
    fun `cyclic startup failure retains the original diagnostic when rollback throws`() {
        val failure = IOException("private cause")
        failure.initCause(IOException("nested", failure))
        val cleanup = IOException("private stop failure")
        val controller = BlockingController(failure, stopFailure = cleanup)
        SingboxDesktopConnection(controller) { StaticSessionEngine() }.use {
            val result = it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertFalse(result.message.contains("private"))
            assertSame(failure, it.snapshot().diagnosticFailure)
            assertSame(cleanup, failure.suppressed.singleOrNull())
            assertTrue(it.stopAndClose())
        }
    }

    private fun profile() = SingboxDesktopProfile.parse(
        """{"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],"outbounds":[{"type":"socks","server":"127.0.0.1","server_port":1080}]}""",
    )

    private class BlockingFailureEngine(
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"

        @Volatile var closed = false
            private set

        override fun start(configJson: String): ProxyEngineSession {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw IllegalStateException("synthetic sing-box startup failure")
        }

        override fun close() {
            closed = true
        }
    }

    private class ImmediateFailureEngine(
        private val failure: Throwable,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"

        @Volatile var closed = false
            private set

        override fun start(configJson: String): ProxyEngineSession = throw failure

        override fun close() {
            closed = true
        }
    }

    private class StaticSessionEngine : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"

        @Volatile var closed = false
            private set

        override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 1080) {}

        override fun close() {
            closed = true
        }
    }

    private class BlockingController(
        private val connectFailure: Throwable? = null,
        private var refuseStopOnce: Boolean = false,
        private var stopFailure: Throwable? = null,
    ) : DesktopProxyRuntimeController {
        override var currentState = DesktopVpnController.State.STOPPED
            private set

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
            return try {
                session = engine.start(configJson)
                connectFailure?.let { throw it }
                DesktopVpnController.State.ACTIVE_UNVERIFIED.also { currentState = it }
            } catch (failure: Throwable) {
                currentState = DesktopVpnController.State.FAILED
                throw failure
            }
        }

        override fun stop(): DesktopVpnController.State {
            stopFailure?.let {
                stopFailure = null
                throw it
            }
            if (refuseStopOnce) {
                refuseStopOnce = false
                currentState = DesktopVpnController.State.FAILED
                return currentState
            }
            session?.close()
            session = null
            currentState = DesktopVpnController.State.STOPPED
            return currentState
        }
    }

    @Test
    fun `dependency guidance takes precedence over broker and wrapper diagnostics`() {
        val dependency = LinuxHelperDependency.DNS_RESOLVER
        for (code in listOf("MISSING_DEPENDENCY", null)) {
            val cause = LinuxHelperBrokerException(
                message = "private helper diagnostic",
                missingDependency = dependency,
                errorCode = code,
            )
            val failure = IOException("private wrapper", cause)
            val connection = SingboxDesktopConnection(BlockingController(failure)) { StaticSessionEngine() }
            connection.use {
                val result = it.connectWithOutcome(
                    profile(),
                ).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                assertTrue(result.cleanupComplete)
                assertEquals(code, result.errorCode)
                assertEquals(dependency.installHint, result.message)
                assertSame(failure, it.snapshot().diagnosticFailure)
            }
        }
    }

    @Test
    fun `unsupported and malformed profiles keep public reasons while missing messages use safe defaults`() {
        for ((failure, message) in listOf(
            UnsupportedOperationException() to "Подключение на этой платформе недоступно.",
            UnsupportedOperationException("Unsupported transport") to "Unsupported transport",
            IllegalArgumentException() to "Профиль sing-box не поддерживается.",
            IllegalArgumentException("Invalid route") to "Invalid route",
        )) {
            val connection = SingboxDesktopConnection(BlockingController()) { throw failure }
            connection.use {
                val result = it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS)
                assertEquals(DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = message), result)
                assertSame(failure, it.snapshot().diagnosticFailure)
            }
        }
    }

    @Test
    fun `startup errors redact DNS names and addresses from the public result`() {
        val failure = IllegalArgumentException("Invalid transport to private.example:443 via 192.0.2.1")
        val connection = SingboxDesktopConnection(BlockingController()) { throw failure }
        connection.use {
            val result = it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
            assertFalse(result.message.contains("private.example"))
            assertFalse(result.message.contains("192.0.2.1"))
            assertSame(failure, it.snapshot().diagnosticFailure)
        }
    }

    @Test
    fun `failed engine disposal blocks replacement and retains a single cleanup diagnostic until retry`() {
        for (alreadySuppressed in listOf(false, true)) {
            val failure = IllegalArgumentException("Invalid transport")
            val cleanup = IOException("private cleanup failure")
            if (alreadySuppressed) failure.addSuppressed(cleanup)
            var closes = 0
            val engine = object : DesktopProxyEngine, AutoCloseable {
                override val id = "singbox"
                override fun start(configJson: String): ProxyEngineSession = throw failure
                override fun close() {
                    if (++closes == 1) throw cleanup
                }
            }
            val connection = SingboxDesktopConnection(BlockingController()) { engine }
            connection.use {
                val result = it.connectWithOutcome(
                    profile(),
                ).get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
                assertFalse(result.cleanupComplete)
                assertTrue(result.message.startsWith("Invalid transport"))
                assertTrue(result.message.contains("Отключить"))
                assertFalse(result.message.contains("private"))
                assertSame(failure, it.snapshot().diagnosticFailure)
                assertSame(cleanup, failure.suppressed.single())
                assertEquals(DesktopVpnController.State.FAILED, it.snapshot().state)
                assertEquals(
                    DesktopEngineStartOutcome.Rejected,
                    it.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS),
                )
                assertTrue(it.stopAndClose())
                assertEquals(DesktopVpnController.State.STOPPED, it.snapshot().state)
                assertNull(it.snapshot().diagnosticFailure)
                assertEquals(2, closes)
            }
        }
    }
}
