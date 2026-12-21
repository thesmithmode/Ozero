package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.WarpRoutedSocksServer

internal class TelegramWssProxyLifecycleTest : TelegramWssProxyLifecycleFixture() {
    @Test
    fun `acceptor can initiate shutdown and an external caller can finish it`() {
        val closed = CountDownLatch(1)
        val proxy = TelegramWssProxy(webSockets = RecordingWebSockets(), closeTransport = {})
        try {
            proxy.start(0) {
                ScriptedListener {
                    proxy.close()
                    closed.countDown()
                    throw IOException("listener stopped")
                }
            }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
        } finally {
            proxy.close()
        }
        assertEquals(0, checkNotNull(proxy.exitSignal()).toCompletableFuture().get(1, TimeUnit.SECONDS))
    }

    @Test
    fun `worker can stop the proxy without waiting for its own relay`() {
        val closed = CountDownLatch(1)
        lateinit var proxy: TelegramWssProxy
        proxy = TelegramWssProxy(
            webSockets = WebSocket.Factory { _, _ ->
                proxy.close()
                closed.countDown()
                throw IllegalStateException("proxy stopped")
            },
            closeTransport = {},
        )
        val client = telegramClient()
        try {
            proxy.start(0) { ScriptedListener { client } }
            assertTrue(closed.await(3, TimeUnit.SECONDS))
            assertTrue(client.released.await(3, TimeUnit.SECONDS))
        } finally {
            proxy.close()
        }
        assertEquals(0, checkNotNull(proxy.exitSignal()).toCompletableFuture().get(1, TimeUnit.SECONDS))
    }

    @Test
    fun `interrupted and timed out shutdown can be retried after the acceptor exits`() {
        for (interrupt in listOf(false, true)) {
            checkShutdownRetry(interrupt)
        }
    }

    private fun checkShutdownRetry(interrupt: Boolean) {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val proxy = TelegramWssProxy(webSockets = RecordingWebSockets(), shutdownTimeoutMs = 500, closeTransport = {})
        val server = object : ServerSocket() {
            override fun bind(endpoint: SocketAddress) = Unit
            override fun getLocalPort() = 12_345
            override fun accept(): Socket {
                entered.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (release.count > 0 && System.nanoTime() < deadline) {
                    try {
                        release.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    } catch (_: InterruptedException) {
                        // Keep the acceptor alive until the test releases it.
                    }
                }
                throw IOException("listener stopped")
            }
        }
        try {
            proxy.start(0) { server }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            if (interrupt) Thread.currentThread().interrupt()
            try {
                val failure = assertThrows(IOException::class.java) { proxy.close() }
                if (interrupt) {
                    assertEquals(InterruptedException::class.java, failure.cause?.javaClass)
                    assertTrue(Thread.currentThread().isInterrupted)
                } else {
                    assertEquals("TGWSS workers did not stop", failure.message)
                }
            } finally {
                Thread.interrupted()
            }
        } finally {
            release.countDown()
            proxy.close()
        }
    }

    @Test
    fun `failed transport shutdown is retried and concurrent shutdown does not hold the start lock`() {
        val attempts = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val failure = AtomicReference<IOException?>()
        val proxy = TelegramWssProxy(
            webSockets = RecordingWebSockets(),
            closeTransport = {
                if (attempts.incrementAndGet() == 1) {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    throw IOException("transport shutdown failed")
                }
            },
        )
        val closer = Thread {
            try {
                proxy.close()
            } catch (error: IOException) {
                failure.set(error)
            }
        }
        closer.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertThrows(IOException::class.java) { proxy.close() }
            assertThrows(IllegalStateException::class.java) { proxy.start() }
        } finally {
            release.countDown()
            closer.join(3_000)
        }
        assertEquals(IOException::class.java, failure.get()?.javaClass)
        proxy.close()
        proxy.close()
        assertEquals(2, attempts.get())
    }

    @Test
    fun `failed WebSocket cannot use raw WARP when fallback is disabled`() {
        ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { warp ->
            warp.soTimeout = 500
            val proxy = TelegramWssProxy(
                webSockets = WebSocket.Factory { _, _ -> error("WebSocket unavailable") },
                warpRelay = WarpSocksRelay(warp.localPort, "user", "password"),
                allowRawWarpFallback = false,
                closeTransport = {},
            )
            proxy.use {
                val client = telegramClient()
                proxy.start(0) { ScriptedListener { client } }
                assertTrue(client.released.await(3, TimeUnit.SECONDS))
                assertThrows(SocketTimeoutException::class.java) { warp.accept() }
            }
        }
    }

    @Test
    fun `SOCKS ingress request matrix returns protocol replies and releases each client`() {
        val proxy = TelegramWssProxy(
            webSockets = WebSocket.Factory { _: Request, _: WebSocketListener ->
                error("invalid or non-Telegram destinations must not open a WebSocket")
            },
            closeTransport = {},
        )
        assertThrows(IllegalArgumentException::class.java) { proxy.start(-1) }
        val port = proxy.start()
        assertThrows(IllegalStateException::class.java) { proxy.start() }

        val handshake = byteArrayOf(5, 1, 0)
        val cases = listOf(
            SocksMatrixCase("unsupported auth method", byteArrayOf(5, 1, 2), byteArrayOf(5, 0xff.toByte())),
            SocksMatrixCase(
                "unsupported SOCKS command",
                handshake + byteArrayOf(5, 2, 0, 1, 1, 2, 3, 4, 0, 80),
                byteArrayOf(5, 0) + socksReply(7),
            ),
            SocksMatrixCase(
                "unsupported address type",
                handshake + byteArrayOf(5, 1, 0, 9),
                byteArrayOf(5, 0) + socksReply(8),
            ),
            SocksMatrixCase(
                "non-Telegram IPv4 destination",
                handshake + byteArrayOf(5, 1, 0, 1, 1, 2, 3, 4, 0, 80),
                byteArrayOf(5, 0) + socksReply(2),
            ),
            SocksMatrixCase(
                "Telegram port outside supported set",
                handshake + byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), 50, 0, 81),
                byteArrayOf(5, 0) + socksReply(2),
            ),
            SocksMatrixCase(
                "recognized Telegram destination with invalid init",
                handshake + byteArrayOf(
                    5,
                    1,
                    0,
                    1,
                    149.toByte(),
                    154.toByte(),
                    167.toByte(),
                    50,
                    1,
                    187.toByte(),
                ) + ByteArray(TelegramInit.SIZE),
                byteArrayOf(5, 0) + socksReply(0),
            ),
        )

        try {
            for (case in cases) {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    client.getOutputStream().write(case.input)
                    client.getOutputStream().flush()
                    assertArrayEquals(case.expected, ByteArray(case.expected.size).also(input::readFully), case.name)
                    assertEquals(-1, input.read(), case.name)
                }
            }
        } finally {
            proxy.close()
        }
        assertEquals(0, checkNotNull(proxy.exitSignal()).toCompletableFuture().get(1, TimeUnit.SECONDS))
        assertThrows(IllegalStateException::class.java) { proxy.start() }
    }

    @Test
    fun `loopback SOCKS relay commits one WSS winner and closes late losers`() {
        val direct = RecordingWebSockets(deferOpen = true)
        val fallback = RecordingWebSockets()
        val transportClosures = AtomicInteger()
        val proxy = TelegramWssProxy(
            webSockets = direct,
            fallbackWebSockets = fallback,
            closeTransport = { transportClosures.incrementAndGet() },
        )
        assertNull(proxy.exitSignal())
        val port = proxy.start()
        val exitSignal = checkNotNull(proxy.exitSignal())

        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                connectToTelegram(input, output)

                val (header, encryptedPacket) = encryptedInitAndPacket()
                output.write(header)
                output.write(encryptedPacket)
                output.flush()

                val slow = checkNotNull(direct.sessions.poll(2, TimeUnit.SECONDS))
                val winner = checkNotNull(fallback.sessions.poll(2, TimeUnit.SECONDS))
                val expectedInit = checkNotNull(TelegramInit.prepare(header, TelegramDestination(2, false)))
                assertEquals("https", winner.request.url.scheme)
                assertEquals("kws2.web.telegram.org", winner.request.url.host)
                assertArrayEquals(expectedInit, checkNotNull(winner.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                assertArrayEquals(encryptedPacket, checkNotNull(winner.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                assertTrue(slow.cancelled)
                assertTrue(slow.sent.isEmpty())
                awaitBytesOut(proxy, encryptedPacket.size.toLong() + expectedInit.size)

                slow.open()
                assertTrue(slow.cancelled)
                assertTrue(slow.sent.isEmpty())

                val reply = byteArrayOf(10, 20, 30, 40)
                winner.listener.onMessage(winner, reply.toByteString())
                assertArrayEquals(reply, ByteArray(reply.size).also { input.readFully(it) })
                assertEquals(reply.size.toLong(), proxy.bytesIn)
                assertTrue(proxy.activeConnections > 0)

                winner.listener.onMessage(winner, "text frames are rejected")
                assertEquals(-1, input.read())
                awaitActiveConnections(proxy, 0)
                assertEquals(0, proxy.activeConnections)
                assertTrue(winner.cancelled)
                assertEquals(reply.size.toLong(), proxy.bytesIn)
            }
        } finally {
            proxy.close()
        }

        assertEquals(1, transportClosures.get())
        assertEquals(0, exitSignal.toCompletableFuture().get(1, TimeUnit.SECONDS))
        assertThrows(IllegalStateException::class.java) { proxy.start() }
        proxy.close()
        assertEquals(1, transportClosures.get())
    }

    @Test
    fun `listener closes rejected protocol and reports its exit exactly once`() {
        val rejected = RecordingWebSockets(protocol = null)
        val transportClosures = AtomicInteger()
        val proxy = TelegramWssProxy(
            webSockets = rejected,
            closeTransport = { transportClosures.incrementAndGet() },
        )
        val port = proxy.start()
        val exitSignal = checkNotNull(proxy.exitSignal())

        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                connectToTelegram(input, output)
                val (header, _) = encryptedInitAndPacket()
                output.write(header)
                output.flush()

                assertEquals(-1, input.read())
                assertTrue(rejected.sessions.isNotEmpty())
                assertTrue(rejected.sessions.all { it.cancelled })
                assertEquals(0L, proxy.bytesOut)
                assertEquals(0L, proxy.bytesIn)
            }
        } finally {
            proxy.close()
        }

        assertEquals(0, exitSignal.toCompletableFuture().get(1, TimeUnit.SECONDS))
        assertEquals(1, transportClosures.get())
    }

    @Test
    fun `a winning fallback transport is preferred for the next Telegram connection`() {
        val direct = RecordingWebSockets(protocol = null)
        val fallback = RecordingWebSockets()
        val proxy = TelegramWssProxy(
            webSockets = direct,
            fallbackWebSockets = fallback,
            closeTransport = {},
        )
        val port = proxy.start()

        try {
            repeat(2) {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    connectToTelegram(input, output)

                    val (header, encryptedPacket) = encryptedInitAndPacket()
                    output.write(header)
                    output.write(encryptedPacket)
                    output.flush()

                    val winner = checkNotNull(fallback.sessions.poll(2, TimeUnit.SECONDS))
                    val expectedInit = checkNotNull(TelegramInit.prepare(header, TelegramDestination(2, false)))
                    assertArrayEquals(expectedInit, checkNotNull(winner.sent.poll(2, TimeUnit.SECONDS)).toByteArray())
                    assertArrayEquals(
                        encryptedPacket,
                        checkNotNull(winner.sent.poll(2, TimeUnit.SECONDS)).toByteArray(),
                    )

                    winner.listener.onMessage(winner, "close this test flow")
                    assertEquals(-1, input.read())
                }
            }

            assertEquals(1, direct.sessions.size)
            assertTrue(direct.sessions.single().cancelled)
            assertTrue(fallback.sessions.isEmpty())
            awaitActiveConnections(proxy, 0)
            assertEquals(0, proxy.activeConnections)
        } finally {
            proxy.close()
        }
    }
}

internal class TelegramWssProxyShutdownTest : TelegramWssProxyLifecycleFixture() {
    @Test
    fun `relay stops on WSS backpressure or rejected packet and reports only committed bytes`() {
        val cases = listOf(
            RelayPressureCase("queue limit", queueSize = 8_388_608L, acceptPackets = true),
            RelayPressureCase("send rejection", queueSize = 0L, acceptPackets = false),
        )

        for (case in cases) {
            val sockets = RecordingWebSockets(queueSize = case.queueSize, acceptPackets = case.acceptPackets)
            val proxy = TelegramWssProxy(webSockets = sockets, closeTransport = {})
            val port = proxy.start()
            try {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    connectToTelegram(input, output)
                    val (header, encryptedPacket) = encryptedInitAndPacket()
                    output.write(header)
                    output.write(encryptedPacket)
                    output.flush()

                    val session = checkNotNull(sockets.sessions.poll(2, TimeUnit.SECONDS))
                    val expectedInit = checkNotNull(TelegramInit.prepare(header, TelegramDestination(2, false)))
                    assertArrayEquals(
                        expectedInit,
                        checkNotNull(session.sent.poll(2, TimeUnit.SECONDS)).toByteArray(),
                        case.name,
                    )
                    assertEquals(-1, input.read(), case.name)
                    assertEquals(expectedInit.size.toLong(), proxy.bytesOut, case.name)
                    assertTrue(session.cancelled, case.name)
                    assertEquals(if (case.acceptPackets) 1 else 2, session.sendAttempts.get(), case.name)
                    awaitActiveConnections(proxy, 0)
                    assertEquals(0, proxy.activeConnections, case.name)
                }
            } finally {
                proxy.close()
            }
        }
    }

    @Test
    fun `closed WSS and failed packet stream release the client without counting rejected data`() {
        val cases = listOf(
            "closing" to { socket: RecordingWebSocket -> socket.listener.onClosing(socket, 1000, "done") },
            "closed" to { socket: RecordingWebSocket -> socket.listener.onClosed(socket, 1000, "done") },
            "failed" to { socket: RecordingWebSocket ->
                socket.listener.onFailure(socket, java.io.IOException("failed"), null)
            },
        )

        for ((name, finish) in cases) {
            val sockets = RecordingWebSockets(deferOpen = true)
            val proxy = TelegramWssProxy(webSockets = sockets, closeTransport = {})
            val port = proxy.start()
            try {
                Socket("127.0.0.1", port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    connectToTelegram(input, output)
                    val (header, _) = encryptedInitAndPacket()
                    output.write(header)
                    output.flush()
                    val session = checkNotNull(sockets.sessions.poll(2, TimeUnit.SECONDS))
                    session.open()
                    val init = checkNotNull(session.sent.poll(2, TimeUnit.SECONDS))
                    assertEquals(TelegramInit.SIZE, init.size, name)
                    assertEquals(init.size.toLong(), proxy.bytesOut)
                    finish(session)
                    assertEquals(-1, input.read(), name)
                    awaitActiveConnections(proxy, 0)
                    assertEquals(init.size.toLong(), proxy.bytesOut, name)
                    assertEquals(0L, proxy.bytesIn, name)
                }
            } finally {
                proxy.close()
            }
        }
    }

    @Test
    fun `partial Telegram init is discarded when client closes before completing header`() {
        val sockets = RecordingWebSockets()
        val proxy = TelegramWssProxy(webSockets = sockets, closeTransport = {})
        val port = proxy.start()
        try {
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                connectToTelegram(input, output)
                output.write(byteArrayOf(1, 2, 3, 4))
                output.flush()
                client.shutdownOutput()
                assertEquals(-1, input.read())
                assertTrue(sockets.sessions.isEmpty())
                assertEquals(0L, proxy.bytesOut)
            }
            awaitActiveConnections(proxy, 0)
        } finally {
            proxy.close()
        }
    }

    @Test
    fun `out of range ports fail before starting transports or occupying the listener`() {
        assertThrows(IllegalArgumentException::class.java) {
            TelegramWssProxy(65_536, "user", "password", protectSocket = { true })
        }
        TelegramWssProxy(webSockets = RecordingWebSockets(), closeTransport = {}).use { proxy ->
            assertThrows(IllegalArgumentException::class.java) { proxy.start(65_536) }
            assertTrue(proxy.start() > 0)
        }
    }

    @Test
    fun `shutdown during probe cancels the pending socket and discards late success`() {
        val records = RecordingWebSockets(deferOpen = true)
        lateinit var proxy: TelegramWssProxy
        val factory = WebSocket.Factory { request, listener ->
            val socket = records.newWebSocket(request, listener)
            proxy.close()
            records.sessions.element().open()
            socket
        }
        proxy = TelegramWssProxy(webSockets = factory, closeTransport = {})
        proxy.use {
            assertNull(proxy.probeRemote(timeoutMs = 0))
            assertTrue(records.sessions.single().cancelled)
            assertNull(proxy.probeRemote(timeoutMs = 0))
            assertEquals(1, records.sessions.size)
        }
    }

    @Test
    fun `probe result is discarded when the selected transport shuts down before returning`() {
        val records = RecordingWebSockets()
        lateinit var proxy: TelegramWssProxy
        val factory = WebSocket.Factory { request, listener ->
            records.newWebSocket(request, listener).also { proxy.close() }
        }
        proxy = TelegramWssProxy(webSockets = factory, closeTransport = {})
        proxy.use {
            assertNull(proxy.probeRemote(timeoutMs = 0))
            assertTrue(records.sessions.single().cancelled)
        }
    }

    @Test
    fun `accept failure remains the terminal signal after shutdown`() {
        for (cause in listOf(IOException("listener lost"), IllegalStateException("accept failure"))) {
            val proxy = TelegramWssProxy(webSockets = RecordingWebSockets(), closeTransport = {})
            proxy.use {
                proxy.start(0) { ScriptedListener { throw cause } }
                val exit = checkNotNull(proxy.exitSignal()).toCompletableFuture()
                val failure = assertThrows(ExecutionException::class.java) { exit.get(3, TimeUnit.SECONDS) }
                assertSame(cause, failure.cause)
                proxy.close()
                assertSame(cause, assertThrows(ExecutionException::class.java) { exit.get() }.cause)
                assertEquals(0, proxy.activeConnections)
            }
        }
    }

    @Test
    fun `a socket accepted during shutdown is released without dispatch`() {
        val client = ScriptedClient(ByteArray(0))
        val records = RecordingWebSockets()
        TelegramWssProxy(webSockets = records, closeTransport = {}).use { proxy ->
            proxy.start(0) {
                ScriptedListener {
                    proxy.close()
                    client
                }
            }
            assertTrue(client.released.await(3, TimeUnit.SECONDS))
            awaitActiveConnections(proxy, 0)
            assertTrue(records.sessions.isEmpty())
            assertEquals(0, checkNotNull(proxy.exitSignal()).toCompletableFuture().get(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `a closed client cannot commit a synchronous WebSocket handshake or start more attempts`() {
        val client = telegramClient()
        val records = RecordingWebSockets(deferOpen = true)
        val returned = CountDownLatch(1)
        val factory = WebSocket.Factory { request, listener ->
            val socket = records.newWebSocket(request, listener)
            client.close()
            records.sessions.element().open()
            returned.countDown()
            socket
        }
        TelegramWssProxy(webSockets = factory, closeTransport = {}).use { proxy ->
            proxy.start(0) { ScriptedListener { client } }
            assertTrue(returned.await(3, TimeUnit.SECONDS))
            val attempt = records.sessions.single()
            assertTrue(attempt.cancelled)
            assertEquals(0, attempt.sendAttempts.get())
            assertEquals(0L, proxy.bytesOut)
        }
    }

    @Test
    fun `client EOF after a successful WebSocket handshake cancels the winner without an extra packet`() {
        val client = telegramClient()
        val records = RecordingWebSockets()
        TelegramWssProxy(webSockets = records, closeTransport = {}).use { proxy ->
            proxy.start(0) { ScriptedListener { client } }
            assertTrue(client.released.await(3, TimeUnit.SECONDS))
            val winner = records.sessions.single()
            assertTrue(winner.cancelled)
            assertEquals(1, winner.sendAttempts.get())
            assertEquals(TelegramInit.SIZE.toLong(), proxy.bytesOut)
            assertEquals(0L, proxy.bytesIn)
        }
    }

    @Test
    fun `full tunnel delegates a non Telegram request and returns the WARP policy rejection`() {
        val checked = LinkedBlockingQueue<String>()
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { error("numeric target must not use a resolver") },
            destinationAllowed = { address ->
                checked.offer(address.hostAddress)
                false
            },
        )
        server.use {
            val endpoint = it.start()
            val records = RecordingWebSockets()
            val proxy = TelegramWssProxy(
                webSockets = records,
                warpRelay = WarpSocksRelay(endpoint.port, endpoint.username, endpoint.password),
                closeTransport = {},
            )
            proxy.use {
                val client = ScriptedClient(byteArrayOf(5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1, 0, 80))
                proxy.start(0) { ScriptedListener { client } }
                assertTrue(client.released.await(3, TimeUnit.SECONDS))
                assertEquals("127.0.0.1", checked.single())
                assertArrayEquals(byteArrayOf(5, 0) + socksReply(4), client.output.toByteArray())
                assertTrue(records.sessions.isEmpty())
            }
        }
    }

    @Test
    fun `a second synchronous probe success cannot override the preferred transport`() {
        val primary = RecordingWebSockets(deferOpen = true)
        val fallback = RecordingWebSockets()
        val competing = WebSocket.Factory { request, listener ->
            fallback.newWebSocket(request, listener).also { primary.sessions.single().open() }
        }
        TelegramWssProxy(primary, fallbackWebSockets = competing, closeTransport = {}).use { proxy ->
            checkNotNull(proxy.probeRemote())
            checkNotNull(proxy.probeRemote())
            assertEquals(1, primary.sessions.size)
            assertEquals(2, fallback.sessions.size)
            assertTrue(primary.sessions.single().cancelled)
            assertTrue(fallback.sessions.all { it.cancelled })
        }
    }

    @Test
    fun `the first binary handshake owns the init even when another opens before the factory returns`() {
        val client = telegramClient()
        val primary = RecordingWebSockets(deferOpen = true)
        val fallback = RecordingWebSockets()
        val competing = WebSocket.Factory { request, listener ->
            fallback.newWebSocket(request, listener).also { primary.sessions.single().open() }
        }
        TelegramWssProxy(primary, fallbackWebSockets = competing, closeTransport = {}).use { proxy ->
            proxy.start(0) { ScriptedListener { client } }
            assertTrue(client.released.await(3, TimeUnit.SECONDS))
            assertTrue(primary.sessions.single().cancelled)
            assertEquals(0, primary.sessions.single().sendAttempts.get())
            assertEquals(1, fallback.sessions.single().sendAttempts.get())
            assertEquals(TelegramInit.SIZE.toLong(), proxy.bytesOut)
        }
    }

    @Test
    fun `shutdown during transport creation cancels pending attempts without launching a fallback`() {
        val client = telegramClient()
        val records = RecordingWebSockets(deferOpen = true)
        val cancelled = CountDownLatch(1)
        lateinit var proxy: TelegramWssProxy
        val factory = WebSocket.Factory { request, listener ->
            val socket = records.newWebSocket(request, listener)
            proxy.close()
            object : WebSocket by socket {
                override fun cancel() {
                    socket.cancel()
                    cancelled.countDown()
                }
            }
        }
        proxy = TelegramWssProxy(factory, fallbackWebSockets = records, closeTransport = {})
        proxy.use {
            proxy.start(0) { ScriptedListener { client } }
            assertTrue(cancelled.await(3, TimeUnit.SECONDS))
            assertTrue(client.isClosed)
            assertTrue(records.sessions.single().cancelled)
            assertEquals(0L, proxy.bytesOut)
        }
    }

    @Test
    fun `closing the proxy or client during the final init read prevents opening transports`() {
        for (shutdown in listOf(false, true)) {
            val records = RecordingWebSockets()
            TelegramWssProxy(webSockets = records, closeTransport = {}).use { proxy ->
                val client = telegramClient { if (shutdown) proxy.close() else it.close() }
                proxy.start(0) { ScriptedListener { client } }
                assertTrue(client.released.await(3, TimeUnit.SECONDS))
                awaitActiveConnections(proxy, 0)
                assertTrue(records.sessions.isEmpty())
                assertEquals(0L, proxy.bytesOut)
            }
        }
    }
}

internal abstract class TelegramWssProxyLifecycleFixture {
    protected fun telegramClient(afterInit: (Socket) -> Unit = {}): ScriptedClient {
        val greeting = byteArrayOf(5, 1, 0)
        val connect = byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), 50, 1, 187.toByte())
        return ScriptedClient(greeting + connect + encryptedInitAndPacket().first, afterInit)
    }

    protected class ScriptedListener(private val firstAccept: () -> Socket) : ServerSocket() {
        private var accepted = false
        private val stopped = CountDownLatch(1)

        override fun bind(endpoint: SocketAddress) = Unit
        override fun getLocalPort() = 12_345
        override fun accept(): Socket {
            if (!accepted) {
                accepted = true
                return firstAccept()
            }
            stopped.await(5, TimeUnit.SECONDS)
            throw IOException("listener closed")
        }

        override fun close() {
            stopped.countDown()
            super.close()
        }
    }

    protected class ScriptedClient(request: ByteArray, afterInit: (Socket) -> Unit = {}) : Socket() {
        private val input = object : ByteArrayInputStream(request) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (count == TelegramInit.SIZE) afterInit(this@ScriptedClient)
                return count
            }
        }
        val output = ByteArrayOutputStream()
        val released = CountDownLatch(1)

        override fun getInputStream() = input
        override fun getOutputStream() = output
        override fun setSoTimeout(timeout: Int) = Unit
        override fun close() {
            super.close()
            released.countDown()
        }
    }

    protected fun connectToTelegram(input: DataInputStream, output: java.io.OutputStream) {
        output.write(byteArrayOf(5, 1, 0))
        output.flush()
        assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also { input.readFully(it) })
        output.write(byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), 50, 1, 187.toByte()))
        output.flush()
        assertArrayEquals(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), ByteArray(10).also { input.readFully(it) })
    }

    protected fun awaitBytesOut(proxy: TelegramWssProxy, expected: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (proxy.bytesOut != expected && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(expected, proxy.bytesOut)
    }

    protected fun awaitActiveConnections(proxy: TelegramWssProxy, expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (proxy.activeConnections != expected && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(expected, proxy.activeConnections)
    }

    protected data class SocksMatrixCase(val name: String, val input: ByteArray, val expected: ByteArray)

    protected fun socksReply(code: Int) = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)

    protected fun encryptedInitAndPacket(): Pair<ByteArray, ByteArray> {
        val header = ByteArray(TelegramInit.SIZE) { it.toByte() }
        val encryptor = Cipher.getInstance("AES/CTR/NoPadding")
        encryptor.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = encryptor.update(ByteArray(TelegramInit.SIZE))
        for (index in 56..59) header[index] = (stream[index].toInt() xor 0xef).toByte()
        header[60] = (stream[60].toInt() xor 2).toByte()
        header[61] = stream[61]
        val packet = encryptor.update(byteArrayOf(1, 11, 22, 33, 44))
        return header to packet
    }

    protected data class RelayPressureCase(val name: String, val queueSize: Long, val acceptPackets: Boolean)

    protected class RecordingWebSockets(
        private val protocol: String? = "binary",
        private val deferOpen: Boolean = false,
        private val queueSize: Long = 0L,
        private val acceptPackets: Boolean = true,
    ) : WebSocket.Factory {
        val sessions = LinkedBlockingQueue<RecordingWebSocket>()

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val session = RecordingWebSocket(request, listener, queueSize, acceptPackets)
            sessions += session
            if (!deferOpen) session.open(protocol)
            return session
        }
    }

    protected class RecordingWebSocket(
        val request: Request,
        val listener: WebSocketListener,
        private val queueSize: Long,
        private val acceptPackets: Boolean,
    ) : WebSocket {
        val sent = LinkedBlockingQueue<ByteString>()
        val sendAttempts = AtomicInteger()

        @Volatile
        var cancelled = false
            private set

        fun open(protocol: String? = "binary") {
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(101)
                .message("Switching Protocols")
                .apply { protocol?.let { header("Sec-WebSocket-Protocol", it) } }
                .build()
            listener.onOpen(this, response)
        }

        override fun request(): Request = request
        override fun queueSize() = queueSize
        override fun send(text: String) = false
        override fun send(bytes: ByteString): Boolean =
            if (sendAttempts.getAndIncrement() == 0 || acceptPackets) sent.offer(bytes) else false
        override fun close(code: Int, reason: String?) = true
        override fun cancel() {
            cancelled = true
        }
    }
}
