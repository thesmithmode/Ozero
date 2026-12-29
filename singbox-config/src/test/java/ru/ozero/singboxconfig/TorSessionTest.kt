package ru.ozero.singboxconfig

import java.io.DataInputStream
import java.net.ServerSocket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TorSessionTest {
    @Test
    fun `a result from an earlier session cannot establish readiness after restart`() = runTest {
        lateinit var session: TorSession
        val bean = LocalProxyBean().apply {
            protocol = "tor"
            serverPort = 9050
        }
        session = TorSession(listener = { true }, check = {
            runBlocking {
                session.stop()
                session.start(bean)
            }
            true
        })
        session.start(bean)
        assertFalse(session.verifyRoute(9050))
        session.stop()
    }

    @Test
    fun `listener result from a stopped session cannot mark its replacement ready`() = runTest {
        lateinit var session: TorSession
        val bean = LocalProxyBean().apply {
            protocol = "tor"
            serverPort = 9050
        }
        session = TorSession(listener = {
            runBlocking {
                session.stop()
                session.start(bean)
            }
            true
        }, check = { true })
        session.start(bean)
        assertFalse(session.isReady())
        session.stop()
    }

    @Test
    fun `readiness requires the active local SOCKS listener and stop invalidates it`() = runTest {
        var listening = true
        val session = TorSession(listener = { listening }, check = { true })
        val bean = LocalProxyBean().apply {
            protocol = "tor"
            serverPort = 9050
        }
        session.start(bean)
        assertTrue(session.isReady())
        listening = false
        assertFalse(session.isReady())
        session.stop()
        listening = true
        assertFalse(session.isReady())
    }

    @Test
    fun `Tor probe sends hostname to SOCKS and fails closed on refusal`() = runTest {
        ServerSocket(0, 1, java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
            server.soTimeout = 5000
            val executor = Executors.newSingleThreadExecutor()
            try {
                val request = executor.submit<String> {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        val input = DataInputStream(socket.getInputStream())
                        val greeting = ByteArray(3).also(input::readFully)
                        check(greeting.contentEquals(byteArrayOf(5, 1, 0)))
                        socket.getOutputStream().write(byteArrayOf(5, 0))
                        val prefix = ByteArray(5).also(input::readFully)
                        check(prefix.take(4) == listOf<Byte>(5, 1, 0, 3))
                        val hostname = ByteArray(prefix[4].toInt() and 255).also(input::readFully)
                        check(input.readUnsignedShort() == 443)
                        socket.getOutputStream().write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
                        hostname.toString(Charsets.US_ASCII)
                    }
                }
                val session = TorSession()
                val bean = LocalProxyBean().apply {
                    protocol = "tor"
                    serverPort = server.localPort
                }
                session.start(bean)
                assertFalse(session.verifyRoute(server.localPort))
                assertEquals("check.torproject.org", request.get(5, TimeUnit.SECONDS))
                session.stop()
            } finally {
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `route checks use requested proxy and stop invalidates session`() = runTest {
        val ports = mutableListOf<Int>()
        val session = TorSession {
            ports.add(it)
            it == 9050
        }
        val bean = LocalProxyBean().apply {
            protocol = "tor"
            serverPort = 9050
        }
        assertEquals(9050, session.start(bean))
        assertTrue(session.verifyRoute(9050))
        assertFalse(session.verifyRoute(10818))
        assertEquals(listOf(9050, 10818), ports)
        session.stop()
        assertFalse(session.isReady())
        assertFalse(session.verifyRoute(9050))
    }

    @Test
    fun `SOCKS probe rejects malformed greeting and connection replies`() = runTest {
        val replies = listOf(
            byteArrayOf(4, 0),
            byteArrayOf(5, 1),
            byteArrayOf(5, 0, 4, 0, 0, 1),
            byteArrayOf(5, 0, 5, 0, 1, 1),
            byteArrayOf(5, 0, 5, 0, 0, 9),
            byteArrayOf(5, 0, 5, 0, 0, 1, 127, 0, 0, 1, 0, 0),
            byteArrayOf(5, 0, 5, 0, 0, 3, 1, 97, 0, 0),
            byteArrayOf(5, 0, 5, 0, 0, 4) + ByteArray(18),
        )
        for (reply in replies) {
            ServerSocket(0, 1, java.net.InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { server ->
                server.soTimeout = 5000
                val executor = Executors.newSingleThreadExecutor()
                try {
                    val request = executor.submit {
                        server.accept().use { socket ->
                            socket.soTimeout = 5000
                            val input = DataInputStream(socket.getInputStream())
                            input.readFully(ByteArray(3))
                            socket.getOutputStream().write(reply, 0, 2)
                            if (reply.size > 2) {
                                val prefix = ByteArray(5).also(input::readFully)
                                input.readFully(ByteArray((prefix[4].toInt() and 255) + 2))
                                socket.getOutputStream().write(reply, 2, reply.size - 2)
                            }
                        }
                    }
                    val session = TorSession()
                    val bean = LocalProxyBean().apply {
                        protocol = "tor"
                        serverPort = server.localPort
                    }
                    session.start(bean)
                    assertFalse(session.verifyRoute(server.localPort))
                    request.get(5, TimeUnit.SECONDS)
                    session.stop()
                } finally {
                    executor.shutdownNow()
                }
            }
        }
    }
}
