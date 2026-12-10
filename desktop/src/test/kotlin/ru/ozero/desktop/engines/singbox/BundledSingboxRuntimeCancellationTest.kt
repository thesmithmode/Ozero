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
import ru.ozero.desktop.vpn.routing.RoutePlan

class BundledSingboxRuntimeCancellationTest {
    @Test
    fun `failed startup keeps primary diagnostic after successful cleanup`() {
        val failure = IllegalStateException("synthetic sing-box startup failure")
        val engine = ImmediateFailureEngine(failure)
        val connection = SingboxDesktopConnection(BlockingController()).apply { engineFactoryOverride = { engine } }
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
        val connection = SingboxDesktopConnection(BlockingController(failure)).apply {
            engineFactoryOverride = { engine }
        }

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
        val connection = SingboxDesktopConnection(BlockingController(failure)).apply {
            engineFactoryOverride = { engine }
        }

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
        val connection = SingboxDesktopConnection(BlockingController()).apply { engineFactoryOverride = { engine } }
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
            session?.close()
            session = null
            currentState = DesktopVpnController.State.STOPPED
            return currentState
        }
    }
}
