package ru.ozero.desktop.engines.warp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.BindException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksListenerTest {
    @Test
    fun `listener setup failure closes an allocated socket before returning the original error`() {
        val setupFailure = IOException("polling unavailable")
        val listener = object : ServerSocket() {
            override fun setSoTimeout(timeout: Int) = throw setupFailure
        }
        WarpRoutedSocksServer({ true }).use { server ->
            val failure = assertThrows(IOException::class.java) { server.start { listener } }
            assertSame(setupFailure, failure)
            assertTrue(failure.suppressed.isEmpty())
            assertTrue(listener.isClosed)
            assertTrue(server.isClosed())
        }
    }

    @Test
    fun `failed bind preserves listener cleanup failure and releases the shared route`() {
        val bindFailure = BindException("listener unavailable")
        val cleanupFailure = IOException("close failed")
        val listener = object : ServerSocket() {
            override fun bind(endpoint: SocketAddress, backlog: Int) = throw bindFailure

            override fun close() {
                super.close()
                throw cleanupFailure
            }
        }
        val route = Route()
        WarpRoutedSocksServer({ true }, warpTargetSocketConnector = route).use { server ->
            val failure = assertThrows(BindException::class.java) { server.start { listener } }
            assertSame(bindFailure, failure)
            assertSame(cleanupFailure, failure.suppressed.single())
            assertTrue(listener.isClosed)
            assertTrue(server.isClosed())
            assertThrows(IllegalStateException::class.java) { server.start() }
        }
        assertEquals(1, route.closes.get())
    }

    @Test
    fun `a non loopback peer is rejected and a subsequent accept failure revokes the listener`() {
        val peer = object : Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        }
        val route = Route()
        val accepted = AtomicInteger()
        val listener = object : ServerSocket() {
            override fun accept(): Socket {
                if (accepted.incrementAndGet() == 1) return peer
                throw IOException("listener failed")
            }
        }
        WarpRoutedSocksServer({ true }, warpTargetSocketConnector = route).use { server ->
            val endpoint = server.start { listener }
            assertTrue(endpoint.port in 1..65_535)
            assertTrue(route.released.await(3, TimeUnit.SECONDS))
            assertTrue(peer.isClosed)
            assertTrue(listener.isClosed)
            assertTrue(server.isClosed())
            assertEquals(2, accepted.get())
        }
        assertEquals(1, route.closes.get())
    }

    @Test
    fun `shutdown during peer validation never dispatches the accepted socket`() {
        val stopped = CountDownLatch(1)
        val route = Route()
        val accepted = object : Socket() {
            override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
        }
        var validatingPeer = false
        lateinit var server: WarpRoutedSocksServer
        server = WarpRoutedSocksServer(
            routeActive = {
                if (validatingPeer) {
                    server.close()
                    stopped.countDown()
                }
                true
            },
            warpTargetSocketConnector = route,
        )
        val listener = object : ServerSocket() {
            override fun accept(): Socket {
                validatingPeer = true
                return accepted
            }
        }
        server.use {
            server.start { listener }
            assertTrue(stopped.await(3, TimeUnit.SECONDS))
        }
        assertTrue(server.isClosed())
        assertTrue(accepted.isClosed)
        assertTrue(listener.isClosed)
        assertEquals(1, route.closes.get())
    }

    @Test
    fun `interrupted shutdown preserves the interrupt and permits retry once accept returns`() {
        val accepting = CountDownLatch(1)
        val returnAccept = CountDownLatch(1)
        val listener = object : ServerSocket() {
            override fun accept(): Socket {
                accepting.countDown()
                check(returnAccept.await(5, TimeUnit.SECONDS))
                throw IOException("listener closed")
            }
        }
        val server = WarpRoutedSocksServer({ true })
        try {
            server.start { listener }
            assertTrue(accepting.await(3, TimeUnit.SECONDS))
            Thread.currentThread().interrupt()
            val failure = assertThrows(IOException::class.java) { server.close() }
            assertTrue(Thread.interrupted())
            assertEquals("WARP SOCKS accept loop did not stop", failure.message)
            assertTrue(listener.isClosed)
            assertTrue(server.isClosed())
        } finally {
            Thread.interrupted()
            returnAccept.countDown()
            server.close()
        }
    }

    @Test
    fun `shutdown cannot authenticate a buffered password and reports a stalled worker until retry`() {
        val passwordBuffered = CountDownLatch(1)
        val deliverPassword = CompletableFuture<Unit>()
        val peer = CompletableFuture<Socket>()
        val listener = object : ServerSocket() {
            private var first = true

            override fun accept(): Socket {
                if (!first) return super.accept()
                first = false
                return peer.join()
            }
        }
        val server = WarpRoutedSocksServer({ true })
        val replies = ByteArrayOutputStream()
        try {
            val endpoint = server.start { listener }
            assertThrows(IllegalArgumentException::class.java) { server.close(0) }
            val username = endpoint.username.toByteArray()
            val password = endpoint.password.toByteArray()
            val request = byteArrayOf(5, 1, 2, 1, username.size.toByte()) + username +
                byteArrayOf(password.size.toByte()) + password
            val buffered = object : ByteArrayInputStream(request) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = super.read(buffer, offset, length)
                    if (available() == 0) {
                        passwordBuffered.countDown()
                        deliverPassword.join()
                    }
                    return count
                }
            }
            peer.complete(
                object : Socket() {
                    override fun getInetAddress(): InetAddress = InetAddress.getLoopbackAddress()
                    override fun setSoTimeout(timeout: Int) = Unit
                    override fun getInputStream() = buffered
                    override fun getOutputStream() = replies
                },
            )
            assertTrue(passwordBuffered.await(3, TimeUnit.SECONDS))
            val failure = assertThrows(IOException::class.java) { server.close(1_000) }
            assertEquals("WARP SOCKS connections did not stop", failure.message)
            assertTrue(server.isClosed())
        } finally {
            deliverPassword.complete(Unit)
            server.close()
        }
        assertEquals(listOf(5, 2, 1, 1), replies.toByteArray().map { it.toInt() })
    }

    private class Route : WarpTargetSocketConnector {
        val closes = AtomicInteger()
        val released = CountDownLatch(1)

        override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection =
            error("Unexpected upstream")

        override fun close() {
            closes.incrementAndGet()
            released.countDown()
        }
    }
}
