package ru.ozero.enginetgwss

import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class TelegramWssProxyRaceCoverageTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

    @Test
    fun `failed endpoint creation falls back through WARP and forwards the pending init exactly once`() {
        val (header, packet) = initAndPacket()
        val response = byteArrayOf(9, 8, 7, 6)
        ServerSocket(0, 1, loopback).use { upstream ->
            upstream.soTimeout = 3000
            val executor = Executors.newSingleThreadExecutor()
            try {
                val server = executor.submit(Callable { serveWarp(upstream, header, packet, response) })
                exchangeWithProxy(upstream.localPort, header, packet, response)
                server.get(5, TimeUnit.SECONDS)
            } finally {
                executor.shutdownNow()
            }
        }
    }

    private fun serveWarp(
        upstream: ServerSocket,
        header: ByteArray,
        packet: ByteArray,
        response: ByteArray,
    ) {
        upstream.accept().use { socket ->
            socket.soTimeout = 3000
            val input = DataInputStream(socket.getInputStream())
            val greeting = ByteArray(3).also { input.readFully(it) }
            assertContentEquals(byteArrayOf(5, 1, 0), greeting)
            socket.getOutputStream().write(byteArrayOf(5, 0))
            val request = ByteArray(10).also { input.readFully(it) }
            assertArrayEquals(
                byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), 41, 1, 187.toByte()),
                request,
            )
            socket.getOutputStream().write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 1))
            assertArrayEquals(header, ByteArray(header.size).also { input.readFully(it) })
            assertArrayEquals(packet, ByteArray(packet.size).also { input.readFully(it) })
            socket.getOutputStream().apply {
                write(response)
                flush()
            }
        }
    }

    private fun exchangeWithProxy(
        upstreamPort: Int,
        header: ByteArray,
        packet: ByteArray,
        response: ByteArray,
    ) {
        TelegramWssProxy(ThrowingFactory(), WarpSocksRelay(upstreamPort)) {}.use { proxy ->
            Socket(loopback, proxy.start()).use { client ->
                client.soTimeout = 3000
                val input = DataInputStream(client.getInputStream())
                client.getOutputStream().apply {
                    write(socksRequest())
                    flush()
                }
                assertArrayEquals(
                    byteArrayOf(5, 0, 5, 0, 0, 1, 0, 0, 0, 0, 0, 0),
                    ByteArray(12).also { input.readFully(it) },
                )
                client.getOutputStream().apply {
                    write(header)
                    write(packet)
                    flush()
                }
                assertArrayEquals(response, ByteArray(response.size).also { input.readFully(it) })
            }
        }
    }

    @Test
    fun `probe returns null when every endpoint factory rejects its request`() {
        TelegramWssProxy(ThrowingFactory()) {}.use { proxy ->
            assertNull(proxy.probeRemote(timeoutMs = 100))
        }
    }

    @Test
    fun `probe timeout cancels pending endpoint attempts and late opens cannot win`() {
        val endpoints = FakeTelegramWebSockets(deferOpen = true)
        TelegramWssProxy(endpoints) {}.use { proxy ->
            assertNull(proxy.probeRemote(timeoutMs = 10))

            val attempts = endpoints.sessions.toList()
            assertTrue(attempts.isNotEmpty())
            assertTrue(attempts.all { it.cancelled.get() })
            attempts.first().open()
            assertTrue(attempts.first().cancelled.get())
        }
    }

    @Test
    fun `duplicate callbacks and a second successful probe cannot change the preferred route`() {
        val direct = FakeTelegramWebSockets(deferOpen = true)
        val fallback = FakeTelegramWebSockets()
        val racing = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                val session = fallback.newWebSocket(request, listener)
                direct.sessions.peek()?.let {
                    it.open()
                    it.listener.onClosed(it, 1000, "done")
                }
                listener.onClosed(session, 1000, "done")
                return session
            }
        }
        TelegramWssProxy(direct, fallbackWebSockets = racing) {}.use { proxy ->
            assertNotNull(proxy.probeRemote(100))
            assertNotNull(proxy.probeRemote(100))
            assertEquals(2, fallback.sessions.size)
            assertEquals(1, direct.sessions.size)
            assertTrue(direct.sessions.single().cancelled.get())
            assertTrue(fallback.sessions.all { it.cancelled.get() })
        }
    }

    @Test
    fun `closing during an upgrade rejects late callbacks and stops launching probes`() {
        lateinit var proxy: TelegramWssProxy
        val endpoints = FakeTelegramWebSockets(deferOpen = true)
        val closing = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                val session = endpoints.newWebSocket(request, listener)
                proxy.close()
                endpoints.sessions.single().open()
                return session
            }
        }
        proxy = TelegramWssProxy(closing) {}
        proxy.use {
            assertNull(it.probeRemote(10))
            assertTrue(endpoints.sessions.single().cancelled.get())
        }
    }

    private class ThrowingFactory : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            throw IllegalArgumentException("unsupported endpoint ${request.url.host}")
    }

    private fun socksRequest(): ByteArray = byteArrayOf(
        5, 1, 0, 5, 1, 0, 1, 149.toByte(), 154.toByte(), 167.toByte(), 41, 1, 187.toByte(),
    )

    private fun initAndPacket(): Pair<ByteArray, ByteArray> {
        val header = ByteArray(64) { it.toByte() }
        val cipher = javax.crypto.Cipher.getInstance("AES/CTR/NoPadding")
        cipher.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(header.copyOfRange(8, 40), "AES"),
            javax.crypto.spec.IvParameterSpec(header.copyOfRange(40, 56)),
        )
        val stream = cipher.update(ByteArray(64))
        for (index in 56..59) header[index] = (stream[index].toInt() xor 0xef).toByte()
        header[60] = (stream[60].toInt() xor 2).toByte()
        header[61] = stream[61]
        return header to cipher.update(byteArrayOf(2) + ByteArray(8))
    }
}
