package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TelegramWssProxyLifecycleTest {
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

    private fun connectToTelegram(input: DataInputStream, output: java.io.OutputStream) {
        output.write(byteArrayOf(5, 1, 0))
        output.flush()
        assertArrayEquals(byteArrayOf(5, 0), ByteArray(2).also { input.readFully(it) })
        output.write(byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), 50, 1, 187.toByte()))
        output.flush()
        assertArrayEquals(byteArrayOf(5, 0, 0, 1, 0, 0, 0, 0, 0, 0), ByteArray(10).also { input.readFully(it) })
    }

    private fun awaitBytesOut(proxy: TelegramWssProxy, expected: Long) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (proxy.bytesOut != expected && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(expected, proxy.bytesOut)
    }

    private fun awaitActiveConnections(proxy: TelegramWssProxy, expected: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (proxy.activeConnections != expected && System.nanoTime() < deadline) Thread.sleep(1)
        assertEquals(expected, proxy.activeConnections)
    }

    private data class SocksMatrixCase(val name: String, val input: ByteArray, val expected: ByteArray)

    private fun socksReply(code: Int) = byteArrayOf(5, code.toByte(), 0, 1, 0, 0, 0, 0, 0, 0)

    private fun encryptedInitAndPacket(): Pair<ByteArray, ByteArray> {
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

    private data class RelayPressureCase(val name: String, val queueSize: Long, val acceptPackets: Boolean)

    private class RecordingWebSockets(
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

    private class RecordingWebSocket(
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
