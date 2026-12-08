package ru.ozero.desktop.vpn.core

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
        val engine = object : DesktopProxyEngine, AutoCloseable {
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

    private class FixtureProxyEngine(
        private val session: ProxyEngineSession,
        private val onClose: () -> Unit,
    ) : DesktopProxyEngine, AutoCloseable {
        override val id = "fixture"

        override fun start(configJson: String): ProxyEngineSession = session

        override fun close() = onClose()
    }
}
