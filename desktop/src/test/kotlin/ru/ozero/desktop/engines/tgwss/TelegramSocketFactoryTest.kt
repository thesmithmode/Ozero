package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramSocketFactoryTest {
    @Test
    fun `protects unconnected sockets and closes them when protection is denied`() {
        val protectedCount = AtomicInteger()
        val factory = TelegramSocketFactory {
            protectedCount.incrementAndGet()
            true
        }
        val socket = factory.createSocket()

        assertEquals(1, protectedCount.get())
        assertFalse(socket.isClosed)
        socket.close()
        assertTrue(socket.isClosed)

        val deniedSocket = AtomicReference<Socket?>()
        val denied = TelegramSocketFactory {
            deniedSocket.set(it)
            false
        }

        assertThrows(IOException::class.java) { denied.createSocket() }
        assertTrue(checkNotNull(deniedSocket.get()).isClosed)
    }

    @Test
    fun `protects and connects all remote address overloads through loopback`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        ServerSocket(0, 4, loopback).use { server ->
            val accepted = Thread { repeat(4) { server.accept().use { } } }.apply {
                isDaemon = true
                start()
            }
            val protected = mutableListOf<Socket>()
            val factory = TelegramSocketFactory {
                protected += it
                true
            }

            factory.createSocket("127.0.0.1", server.localPort).use { socket ->
                assertTrue(socket.isConnected)
            }
            factory.createSocket(loopback, server.localPort).use { socket ->
                assertTrue(socket.isConnected)
            }
            factory.createSocket("127.0.0.1", server.localPort, loopback, 0).use { socket ->
                assertTrue(socket.isConnected)
                assertTrue(socket.localAddress.isLoopbackAddress)
            }
            factory.createSocket(loopback, server.localPort, loopback, 0).use { socket ->
                assertTrue(socket.isConnected)
                assertTrue(socket.localAddress.isLoopbackAddress)
            }

            accepted.join(TimeUnit.SECONDS.toMillis(2))
            assertFalse(accepted.isAlive)
            assertEquals(4, protected.size)
            assertTrue(protected.all { it.isConnected })
        }
    }

    @Test
    fun `closes a protected socket when connection establishment fails`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val reservedPort = ServerSocket(0, 1, loopback).use { it.localPort }
        val attemptedSocket = AtomicReference<Socket?>()
        val factory = TelegramSocketFactory {
            attemptedSocket.set(it)
            true
        }

        assertThrows(IOException::class.java) { factory.createSocket(loopback, reservedPort) }
        assertTrue(checkNotNull(attemptedSocket.get()).isClosed)
    }
}
