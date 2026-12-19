package ru.ozero.desktop.engines.tgwss

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UnderlaySocketOwnershipTest {
    private val endpoint = InetSocketAddress(InetAddress.getLoopbackAddress(), 443)

    @Test
    fun unconnectedSocketRejectsIoAndCanBeClosedWithoutAcquiringADelegate() {
        val socket = TelegramUnderlaySocketFactory { _, _ -> error("Unexpected connection") }.createSocket()
        socket.bind(null)
        assertFalse(socket.isConnected)
        assertFalse(socket.isBound)
        assertFalse(socket.isClosed)
        assertFalse(socket.isInputShutdown)
        assertFalse(socket.isOutputShutdown)
        assertNull(socket.inetAddress)
        assertNull(socket.channel)
        assertNull(socket.localSocketAddress)
        assertNull(socket.remoteSocketAddress)
        assertTrue(socket.localAddress.isLoopbackAddress)
        assertEquals(-1, socket.localPort)
        assertEquals(0, socket.port)
        assertEquals(0, socket.soTimeout)
        assertFalse(socket.keepAlive)
        assertFalse(socket.tcpNoDelay)
        assertThrows(IllegalArgumentException::class.java) { socket.soTimeout = -1 }
        assertThrows(IOException::class.java) { socket.bind(endpoint) }
        assertThrows(IOException::class.java) { socket.connect(null) }
        assertThrows(IOException::class.java) { socket.shutdownInput() }
        assertThrows(IOException::class.java) { socket.shutdownOutput() }
        assertThrows(IOException::class.java) { socket.getInputStream() }
        assertThrows(IOException::class.java) { socket.getOutputStream() }
        socket.close()
        socket.close()
        assertTrue(socket.isClosed)
        assertThrows(IOException::class.java) { socket.connect(endpoint) }
    }

    @Test
    fun competingConnectPublishesOnlyFirstCompletedDelegateAndClosesLateSocket() {
        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = Delegate()
        val second = Delegate()
        val socket = TelegramUnderlaySocketFactory { _, timeout ->
            if (timeout == 1) {
                blocked.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                first
            } else {
                second
            }
        }.createSocket()
        val pending = FutureTask { socket.connect(endpoint, 1) }
        val worker = thread(isDaemon = true) { pending.run() }
        try {
            assertTrue(blocked.await(5, TimeUnit.SECONDS))
            socket.connect(endpoint, 2)
            release.countDown()
            val failure = assertThrows(ExecutionException::class.java) { pending.get(5, TimeUnit.SECONDS) }
            assertTrue(failure.cause is IOException)
            assertTrue(first.isClosed)
            assertFalse(second.isClosed)
            assertThrows(IOException::class.java) { socket.connect(endpoint) }
            socket.soTimeout = 72
            assertEquals(72, second.soTimeout)
            assertEquals(0, first.timeout)
        } finally {
            release.countDown()
            socket.close()
            worker.join(5000)
        }
        assertEquals(1, first.closes.get())
        assertEquals(1, second.closes.get())
    }

    @Test
    fun connectorFailureDoesNotPublishDelegateAndWildcardOverloadsForwardExactTarget() {
        val delegate = Delegate()
        val calls = mutableListOf<InetSocketAddress>()
        val factory = TelegramUnderlaySocketFactory { address, _ ->
            calls += address
            if (calls.size == 1) throw IOException("unavailable")
            delegate
        }
        val socket = factory.createSocket()
        assertThrows(IOException::class.java) { socket.connect(endpoint) }
        assertFalse(socket.isClosed)
        socket.connect(endpoint)
        assertFalse(socket.isBound)
        assertFalse(socket.isConnected)
        delegate.close()
        assertTrue(socket.isClosed)
        socket.close()
        assertEquals(listOf(endpoint, endpoint), calls)
        val wildcard = InetAddress.getByAddress(ByteArray(4))
        val host = InetAddress.getByName("127.0.0.1")
        val fresh = TelegramUnderlaySocketFactory { address, _ ->
            assertEquals(InetSocketAddress(host, 443), address)
            Delegate()
        }
        fresh.createSocket(host, 443, wildcard, 0).close()
        fresh.createSocket("127.0.0.1", 443, wildcard, 0).close()
        assertThrows(IOException::class.java) { fresh.createSocket(host, 443, wildcard, 1) }
    }

    @Test
    fun closingDuringConnectorCallbackRejectsAndReleasesUnpublishedDelegate() {
        val delegate = Delegate()
        lateinit var socket: Socket
        socket = TelegramUnderlaySocketFactory { _, _ ->
            socket.close()
            delegate
        }.createSocket()
        val failure = assertThrows(IOException::class.java) { socket.connect(endpoint) }
        assertEquals("TGWSS underlay socket closed during connect", failure.message)
        assertEquals(1, delegate.closes.get())
        assertTrue(socket.isClosed)
        assertFalse(socket.isConnected)
        assertThrows(IOException::class.java) { socket.getOutputStream() }
    }

    private class Delegate : Socket() {
        val closes = AtomicInteger()
        var timeout = 0

        override fun setSoTimeout(value: Int) {
            timeout = value
        }

        override fun getSoTimeout() = timeout
        override fun setTcpNoDelay(on: Boolean) = Unit
        override fun setKeepAlive(on: Boolean) = Unit
        override fun isClosed() = closes.get() > 0
        override fun close() {
            closes.incrementAndGet()
        }
    }
}
