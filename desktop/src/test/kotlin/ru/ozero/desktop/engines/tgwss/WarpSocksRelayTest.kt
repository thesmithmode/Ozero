package ru.ozero.desktop.engines.tgwss

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpSocksRelayTest {
    @Test
    fun `upstream response parser accepts address types and validates UDP association addresses`() {
        val ipv4 = response(type = 1, address = byteArrayOf(127, 0, 0, 1), port = 1234)
        val domain = response(type = 3, address = "proxy.example".toByteArray(), port = 443)
        val ipv6 = response(type = 4, address = ByteArray(16).also { it[15] = 1 }, port = 53)

        assertArrayEquals(ipv4, WarpSocksRelay.readResponse(input(ipv4), command = 1))
        assertArrayEquals(domain, WarpSocksRelay.readResponse(input(domain), command = 1))
        assertArrayEquals(ipv6, WarpSocksRelay.readResponse(input(ipv6), command = 1))

        val wildcardUdp = response(type = 1, address = ByteArray(4), port = 1234)
        val normalizedUdp = response(type = 1, address = byteArrayOf(127, 0, 0, 1), port = 1234)
        assertArrayEquals(normalizedUdp, WarpSocksRelay.readResponse(input(wildcardUdp), command = 3))
    }

    @Test
    fun `upstream response parser rejects malformed and nonlocal UDP endpoints`() {
        val malformed = listOf(
            response(version = 4, type = 1, address = byteArrayOf(127, 0, 0, 1), port = 80),
            response(reserved = 1, type = 1, address = byteArrayOf(127, 0, 0, 1), port = 80),
            response(type = 2, address = byteArrayOf(127, 0, 0, 1), port = 80),
            byteArrayOf(5, 0, 0, 3, 0),
        )
        malformed.forEach { frame ->
            assertThrows(java.io.IOException::class.java) { WarpSocksRelay.readResponse(input(frame), command = 1) }
        }

        listOf(
            response(type = 3, address = "localhost".toByteArray(), port = 1234),
            response(type = 1, address = byteArrayOf(192.toByte(), 0, 2, 1), port = 1234),
            response(type = 1, address = byteArrayOf(127, 0, 0, 1), port = 0),
        ).forEach { frame ->
            assertThrows(java.io.IOException::class.java) { WarpSocksRelay.readResponse(input(frame), command = 3) }
        }
    }

    @Test
    fun `relay authenticates upstream and forwards both TCP directions`() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 1, loopback).use { upstreamServer ->
            upstreamServer.soTimeout = SOCKET_TIMEOUT_MS
            val upstreamFailure = AtomicReference<Throwable?>()
            val upstreamFinished = CountDownLatch(1)
            val upstream = Thread {
                try {
                    upstreamServer.accept().use { socket ->
                        socket.soTimeout = SOCKET_TIMEOUT_MS
                        val input = DataInputStream(socket.getInputStream())
                        val output = socket.getOutputStream()
                        assertArrayEquals(byteArrayOf(5, 1, 2), input.readNBytes(3))
                        output.write(byteArrayOf(5, 2))
                        output.flush()

                        assertEquals(1, input.readUnsignedByte())
                        val username = input.readNBytes(input.readUnsignedByte()).toString(Charsets.US_ASCII)
                        val password = input.readNBytes(input.readUnsignedByte()).toString(Charsets.US_ASCII)
                        assertEquals("usr", username)
                        assertEquals("pwd", password)
                        output.write(byteArrayOf(1, 0))
                        output.flush()

                        assertArrayEquals(
                            byteArrayOf(5, 1, 0, 1, 127, 0, 0, 1, 1, 187.toByte()),
                            input.readNBytes(10),
                        )
                        output.write(response(type = 1, address = byteArrayOf(127, 0, 0, 1), port = 4000))
                        output.flush()

                        assertEquals("ping", input.readNBytes(4).toString(Charsets.UTF_8))
                        assertEquals(-1, input.read())
                        output.write("pong".toByteArray())
                        output.flush()
                    }
                } catch (failure: Throwable) {
                    upstreamFailure.set(failure)
                } finally {
                    upstreamFinished.countDown()
                }
            }.apply {
                isDaemon = true
                start()
            }

            socketPair().use { (client, relaySide) ->
                val relay = WarpSocksRelay(upstreamServer.localPort, "usr", "pwd")
                val relayThread = Thread {
                    relay.relay(
                        relaySide,
                        DataInputStream(relaySide.getInputStream()),
                        SocksRequest(1, byteArrayOf(127, 0, 0, 1), 443, 1),
                    )
                }.apply {
                    isDaemon = true
                    start()
                }

                val actualResponse = DataInputStream(client.getInputStream()).readNBytes(10)
                assertArrayEquals(
                    response(type = 1, address = byteArrayOf(127, 0, 0, 1), port = 4000),
                    actualResponse,
                )
                client.getOutputStream().write("ping".toByteArray())
                client.getOutputStream().flush()
                client.shutdownOutput()
                assertEquals("pong", client.getInputStream().readBytes().toString(Charsets.UTF_8))

                relayThread.join(SOCKET_TIMEOUT_MS.toLong())
                assertFalse(relayThread.isAlive)
                assertTrue(upstreamFinished.await(SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
                assertNull(upstreamFailure.get())
                relay.close()
            }
            upstream.join(SOCKET_TIMEOUT_MS.toLong())
            assertFalse(upstream.isAlive)
        }
    }

    @Test
    fun `closing relay interrupts an active upstream handshake and closes the client`() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 1, loopback).use { upstreamServer ->
            upstreamServer.soTimeout = SOCKET_TIMEOUT_MS
            val upstreamAccepted = CountDownLatch(1)
            val upstream = Thread {
                runCatching {
                    upstreamServer.accept().use { socket ->
                        upstreamAccepted.countDown()
                        socket.getInputStream().readBytes()
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }

            socketPair().use { (client, relaySide) ->
                client.soTimeout = SOCKET_TIMEOUT_MS
                val relay = WarpSocksRelay(upstreamServer.localPort, "usr", "pwd")
                val relayThread = Thread {
                    relay.relay(
                        relaySide,
                        DataInputStream(relaySide.getInputStream()),
                        SocksRequest(1, byteArrayOf(127, 0, 0, 1), 443, 1),
                    )
                }.apply {
                    isDaemon = true
                    start()
                }

                assertTrue(upstreamAccepted.await(SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
                relay.close()
                try {
                    val reply = client.getInputStream().readBytes()
                    assertTrue(reply.isEmpty() || reply.contentEquals(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0)))
                } catch (_: SocketException) {
                    // Closing a socket with unread data can reset the peer.
                }

                relayThread.join(SOCKET_TIMEOUT_MS.toLong())
                assertFalse(relayThread.isAlive)
            }
            upstream.join(SOCKET_TIMEOUT_MS.toLong())
            assertFalse(upstream.isAlive)
        }
    }

    private fun input(frame: ByteArray) = DataInputStream(ByteArrayInputStream(frame))

    private fun response(
        version: Int = 5,
        reserved: Int = 0,
        type: Int,
        address: ByteArray,
        port: Int,
    ): ByteArray = byteArrayOf(version.toByte(), 0, reserved.toByte(), type.toByte()) +
        (if (type == 3) byteArrayOf(address.size.toByte()) else byteArrayOf()) +
        address + byteArrayOf((port shr 8).toByte(), port.toByte())

    private fun socketPair(): LocalSocketPair {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        ServerSocket(0, 1, loopback).use { listener ->
            listener.soTimeout = SOCKET_TIMEOUT_MS
            val client = Socket(loopback, listener.localPort).apply { soTimeout = SOCKET_TIMEOUT_MS }
            val relay = listener.accept().apply { soTimeout = SOCKET_TIMEOUT_MS }
            return LocalSocketPair(client, relay)
        }
    }

    private data class LocalSocketPair(val client: Socket, val relay: Socket) : AutoCloseable {
        override fun close() {
            client.close()
            relay.close()
        }
    }

    private companion object {
        const val SOCKET_TIMEOUT_MS = 2_000
    }
}
