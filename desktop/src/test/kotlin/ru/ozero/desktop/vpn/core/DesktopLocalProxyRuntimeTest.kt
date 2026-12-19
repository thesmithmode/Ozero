package ru.ozero.desktop.vpn.core

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopLocalProxyRuntimeTest {
    @Test
    fun `starts and closes an existing proxy engine as a loopback SOCKS session`() {
        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val engineClosed = AtomicBoolean()
        val engine = FixtureProxyEngine(
            session = ProxyEngineSession("127.0.0.1", listener.localPort) { listener.close() },
            onClose = { engineClosed.set(true) },
        )

        val session = DesktopLocalProxyRuntime.start(engine, "fixture-config")

        assertEquals("127.0.0.1", session.endpoint.host)
        assertEquals(listener.localPort, session.endpoint.port)
        assertTrue(session.isAlive())
        Socket(session.endpoint.host, session.endpoint.port).use { socket ->
            assertTrue(socket.isConnected)
        }
        session.close()
        session.close()

        assertTrue(engineClosed.get())
        assertTrue(listener.isClosed)
        assertFalse(session.isAlive())
    }

    @Test
    fun `rejects a non-loopback endpoint and cleans up the engine`() {
        val engineClosed = AtomicBoolean()
        val sessionClosed = AtomicBoolean()
        val engine = FixtureProxyEngine(
            session = ProxyEngineSession("0.0.0.0", 1080) { sessionClosed.set(true) },
            onClose = { engineClosed.set(true) },
        )

        assertThrows(IllegalArgumentException::class.java) {
            DesktopLocalProxyRuntime.start(engine, "fixture-config")
        }

        assertTrue(sessionClosed.get())
        assertTrue(engineClosed.get())
    }

    @Test
    fun `cleans up the engine when startup fails`() {
        val engineClosed = AtomicBoolean()
        val engine = object : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
            override val id = "fixture"
            override fun start(configJson: String): ProxyEngineSession = error("fixture startup failed")
            override fun close() {
                engineClosed.set(true)
            }
        }

        assertThrows(IllegalStateException::class.java) {
            DesktopLocalProxyRuntime.start(engine, "fixture-config")
        }

        assertTrue(engineClosed.get())
    }

    @Test
    fun `attempts both cleanup actions and preserves their failures`() {
        val proxyCleanupFailure = IllegalStateException("proxy cleanup failed")
        val engineCleanupFailure = IllegalArgumentException("engine cleanup failed")
        val engine = FixtureProxyEngine(
            session = ProxyEngineSession("0.0.0.0", 1080) { throw proxyCleanupFailure },
            onClose = { throw engineCleanupFailure },
        )

        val startFailure = assertThrows(IllegalArgumentException::class.java) {
            DesktopLocalProxyRuntime.start(engine, "fixture-config")
        }

        assertEquals(2, startFailure.suppressed.size)
        assertSame(proxyCleanupFailure, startFailure.suppressed[0])
        assertSame(engineCleanupFailure, startFailure.suppressed[1])
    }

    @Test
    fun `does not self suppress when startup and engine cleanup share a failure`() {
        val sharedFailure = IllegalStateException("shared failure")
        val engine = object : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
            override val id = "fixture"
            override fun start(configJson: String): ProxyEngineSession = throw sharedFailure
            override fun close() = throw sharedFailure
        }

        val failure = assertThrows(IllegalStateException::class.java) {
            DesktopLocalProxyRuntime.start(engine, "fixture-config")
        }

        assertSame(sharedFailure, failure)
        assertEquals(0, failure.suppressed.size)
    }

    @Test
    fun `attempts engine cleanup when closing an active proxy session fails`() {
        val proxyCleanupFailure = IllegalStateException("proxy cleanup failed")
        val engineCleanupFailure = IllegalArgumentException("engine cleanup failed")
        val engineCleanupAttempted = AtomicBoolean()
        val engine = FixtureProxyEngine(
            session = ProxyEngineSession("127.0.0.1", 1080) { throw proxyCleanupFailure },
            onClose = {
                engineCleanupAttempted.set(true)
                throw engineCleanupFailure
            },
        )
        val session = DesktopLocalProxyRuntime.start(engine, "fixture-config")

        val failure = assertThrows(IllegalStateException::class.java) { session.close() }

        assertSame(proxyCleanupFailure, failure)
        assertEquals(1, failure.suppressed.size)
        assertSame(engineCleanupFailure, failure.suppressed.single())
        assertTrue(engineCleanupAttempted.get())
    }

    @Test
    fun `retry closes only incomplete resources and avoids suppressing the same failure`() {
        for (failSession in listOf(false, true)) {
            var sessions = 0
            var engines = 0
            val shared = IllegalStateException("busy")
            val engine = FixtureProxyEngine(
                session = ProxyEngineSession("127.0.0.1", 1080) {
                    if (++sessions == 1 && failSession) throw shared
                },
                onClose = { if (++engines == 1) throw shared },
            )
            val active = DesktopLocalProxyRuntime.start(engine, "{}")
            assertSame(shared, assertThrows(IllegalStateException::class.java) { active.close() })
            assertTrue(shared.suppressed.isEmpty())
            assertEquals(failSession, active.isAlive())
            active.close()
            active.close()
            assertFalse(active.isAlive())
            assertEquals(if (failSession) 2 else 1, sessions)
            assertEquals(2, engines)
        }
    }

    @Test
    fun `session owned engine requires no additional cleanup and reports process exit`() {
        val exit = java.util.concurrent.CompletableFuture<Int>()
        var closes = 0
        val engine = object : DesktopLoopbackOnlyProxyEngine {
            override val id = "fixture"
            override fun start(configJson: String) = ProxyEngineSession(configJson, 1, exit) { closes++ }
        }
        DesktopLocalProxyRuntime.start(engine, "127.0.0.1").use {
            assertTrue(it.isAlive())
            exit.complete(1)
            assertFalse(it.isAlive())
        }
        assertThrows(IllegalArgumentException::class.java) { DesktopLocalProxyRuntime.start(engine, "::1") }
        assertEquals(2, closes)
    }

    @Test
    fun `port boundaries preserve valid endpoints and unwind invalid sessions`() {
        for (port in listOf(-1, 0, 1, 65_535, 65_536)) {
            val cleanup = mutableListOf<String>()
            val exit = java.util.concurrent.CompletableFuture<Int>()
            val engine = object : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
                override val id = "fixture"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", port, exit) {
                    cleanup += "session"
                }
                override fun close() {
                    cleanup += "engine"
                }
            }
            if (port == 1 || port == 65_535) {
                DesktopLocalProxyRuntime.start(engine, "{}").use { assertEquals(port, it.endpoint.port) }
                assertEquals(listOf("session", "engine"), cleanup)
            } else {
                assertThrows(IllegalArgumentException::class.java) { DesktopLocalProxyRuntime.start(engine, "{}") }
                assertEquals(listOf("engine"), cleanup)
                assertEquals(0, exit.numberOfDependents)
            }
        }
    }

    private class FixtureProxyEngine(
        private val session: ProxyEngineSession,
        private val onClose: () -> Unit,
    ) : DesktopLoopbackOnlyProxyEngine, AutoCloseable {
        override val id = "fixture"

        override fun start(configJson: String): ProxyEngineSession = session

        override fun close() = onClose()
    }
}
