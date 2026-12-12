package ru.ozero.desktop.engines.singbox

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopProxyRuntimeController
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.RoutePlan

@EnabledOnOs(OS.LINUX, OS.WINDOWS)
class SingboxConnectionRollbackTest {
    private val engine = Engine()
    private val controller = Controller()
    private val connection = SingboxDesktopConnection(controller).apply { engineFactoryOverride = { engine } }

    private fun profile(port: Int = 1081) = SingboxDesktopProfile.parse(
        """
        {
          "inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
          "outbounds":[
            {"type":"socks","tag":"proxy","server":"127.0.0.1","server_port":$port},
            {"type":"direct","tag":"direct"}
          ],
          "route":{"final":"proxy"}
        }
        """.trimIndent(),
    )

    private fun connect() = connection.connectWithOutcome(profile()).get(5, TimeUnit.SECONDS)

    private fun awaitIdle() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (connection.snapshot().operationPending && System.nanoTime() < deadline) Thread.sleep(5)
        assertFalse(connection.snapshot().operationPending)
    }

    @Test
    fun `wrapper order is committed once and duplicate starts cannot replace a verified chain`() {
        connection.use {
            val result = it.connectWithOutcome(profile(), listOf(profile(1082), profile(1083)))
            assertEquals(DesktopEngineStartOutcome.Started, result.get(5, TimeUnit.SECONDS))
            val proxies = JSONObject(engine.json).getJSONArray("outbounds")
            val ports = (0..2).map { index -> proxies.getJSONObject(index).getInt("server_port") }
            assertEquals(listOf(1082, 1083, 1081), ports)
            assertFalse(proxies.getJSONObject(0).has("detour"))
            assertEquals("ozero-chain-0", proxies.getJSONObject(1).getString("detour"))
            assertEquals("ozero-chain-1", proxies.getJSONObject(2).getString("detour"))
            assertTrue(it.markVerified())
            assertEquals(DesktopEngineStartOutcome.Rejected, connect())
            it.connect(profile())
            assertEquals(1, engine.starts)
            assertEquals(State.VERIFIED, it.snapshot().state)
        }
        assertEquals(1, engine.closes)
        assertEquals(DesktopEngineStartOutcome.Rejected, connect())
        connection.disconnect()
        assertFalse(connection.snapshot().operationPending)
    }

    @Test
    fun `disconnect can retry controller failure and engine disposal without replacing the session`() {
        val stopError = IOException("private stop details")
        val closeError = IOException("private engine details")
        connection.use {
            it.disconnect()
            assertFalse(it.snapshot().operationPending)
            assertEquals(DesktopEngineStartOutcome.Started, connect())
            controller.beforeStop = { throw stopError }
            it.disconnect()
            awaitIdle()
            assertSame(stopError, it.snapshot().diagnosticFailure)
            assertFalse(it.snapshot().errorMessage.orEmpty().contains("private"))
            assertEquals(0, engine.closes)
            controller.beforeStop = {}
            engine.closeFailure = closeError
            it.disconnect()
            awaitIdle()
            assertSame(closeError, it.snapshot().diagnosticFailure)
            assertEquals(State.FAILED, it.snapshot().state)
            assertEquals(DesktopEngineStartOutcome.Rejected, connect())
            engine.closeFailure = null
            it.disconnect()
            awaitIdle()
            assertEquals(State.STOPPED, it.snapshot().state)
            assertNull(it.snapshot().diagnosticFailure)
            assertNull(it.snapshot().errorMessage)
            assertEquals(2, engine.closes)
            assertEquals(1, engine.sessionCloses)
        }
    }

    @Test
    fun `close reports provider failure then retries shutdown with the retained engine`() {
        val failure = IOException("provider")
        connection.use {
            assertEquals(DesktopEngineStartOutcome.Started, connect())
            controller.beforeStop = { throw failure }
            assertFalse(it.stopAndClose())
            assertSame(failure, it.snapshot().diagnosticFailure)
            assertEquals(0, engine.closes)
            controller.beforeStop = {}
            assertTrue(it.stopAndClose())
            assertEquals(1, engine.closes)
            assertNull(it.snapshot().diagnosticFailure)
        }
    }

    @Test
    fun `delayed start cancellation reports incomplete cleanup until the provider confirms stop`() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        controller.afterStart = {
            entered.countDown()
            check(proceed.await(5, TimeUnit.SECONDS))
        }
        controller.refuseStop = true
        connection.use {
            val pending = it.connectWithOutcome(profile())
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertEquals(DesktopEngineStartOutcome.Rejected, connect())
                assertTrue(it.cancelConnect())
                it.disconnect()
            } finally {
                proceed.countDown()
            }
            val result = pending.get(5, TimeUnit.SECONDS) as DesktopEngineStartOutcome.Failed
            assertFalse(result.cleanupComplete)
            assertEquals(State.FAILED, it.snapshot().state)
            assertFalse(it.cancelConnect())
            assertEquals(0, engine.closes)
            controller.refuseStop = false
            it.disconnect()
            awaitIdle()
            assertEquals(State.STOPPED, it.snapshot().state)
            assertEquals(1, engine.closes)
        }
    }

    @Test
    fun `provider losing the session before publishing success triggers rollback`() {
        controller.afterStart = { controller.currentState = State.FAILED }
        connection.use {
            val result = connect() as DesktopEngineStartOutcome.Failed
            assertTrue(result.cleanupComplete)
            assertEquals(State.STOPPED, it.snapshot().state)
            assertEquals("Sing-box did not reach an active startup state", it.snapshot().diagnosticFailure?.message)
            assertEquals(1, engine.sessionCloses)
            assertEquals(1, engine.closes)
        }
    }

    @Test
    fun `interrupted close leaves shutdown retryable while the executor finishes stopping`() {
        val entered = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        connection.use { client ->
            assertEquals(DesktopEngineStartOutcome.Started, connect())
            controller.beforeStop = {
                entered.countDown()
                check(proceed.await(10, TimeUnit.SECONDS))
            }
            var stopped = true
            var interrupted = false
            val waiter = thread(isDaemon = true) {
                stopped = client.stopAndClose()
                interrupted = Thread.currentThread().isInterrupted
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertTrue(client.snapshot().disconnecting)
                waiter.interrupt()
                waiter.join(5_000)
                assertFalse(waiter.isAlive)
                assertFalse(stopped)
                assertTrue(interrupted)
            } finally {
                proceed.countDown()
            }
            assertTrue(client.stopAndClose())
            assertEquals(1, engine.closes)
            assertEquals(1, engine.sessionCloses)
        }
    }

    private class Engine : DesktopProxyEngine, AutoCloseable {
        override val id = "singbox"
        var json = ""
        var starts = 0
        var closes = 0
        var sessionCloses = 0
        var closeFailure: IOException? = null

        override fun start(configJson: String): ProxyEngineSession {
            starts++
            json = configJson
            return ProxyEngineSession("127.0.0.1", 1080) { sessionCloses++ }
        }

        override fun close() {
            closes++
            closeFailure?.let { throw it }
        }
    }

    private class Controller : DesktopProxyRuntimeController {
        @Volatile
        override var currentState = State.STOPPED
        var afterStart: () -> Unit = {}
        var beforeStop: () -> Unit = {}
        var refuseStop = false
        private var session: ProxyEngineSession? = null

        override fun markVerified(): Boolean {
            if (currentState != State.ACTIVE_UNVERIFIED) return false
            currentState = State.VERIFIED
            return true
        }

        override fun connect(
            engine: DesktopProxyEngine,
            configJson: String,
            tunnelConfig: HevSocksTunnelConfig,
            routePlan: RoutePlan,
            privilegedProvider: HevPrivilegedProvider,
        ): State {
            currentState = State.STARTING
            session = engine.start(configJson)
            currentState = State.ACTIVE_UNVERIFIED
            afterStart()
            return State.ACTIVE_UNVERIFIED
        }

        override fun stop(): State {
            beforeStop()
            if (refuseStop) {
                currentState = State.FAILED
                return currentState
            }
            session?.close()
            session = null
            currentState = State.STOPPED
            return currentState
        }
    }
}
