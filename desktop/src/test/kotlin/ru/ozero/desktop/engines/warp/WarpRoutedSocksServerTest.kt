package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksServerTest {
    @Test
    fun `TCP CONNECT relays only to permitted destination and closes before route release`() {
        ServerSocket(0, 1, LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply { isDaemon = true; start() }
            val routeActive = AtomicBoolean(true)
            val server = WarpRoutedSocksServer(routeActive::get) { it.isLoopbackAddress }
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output)
                output.write(connectRequest(upstream.localPort))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                input.readFully(ByteArray(8))
                output.write(byteArrayOf(11, 12, 13))
                output.flush()
                assertEquals(11, input.read())
                assertEquals(12, input.read())
                assertEquals(13, input.read())
                routeActive.set(false)
                server.close()
                assertEquals(-1, input.read())
            }
            assertFalse(upstreamThread.isAlive)
        }
    }

    @Test
    fun `UDP ASSOCIATE pins the client endpoint and relays a permitted datagram`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 2_000
            val echoThread = Thread {
                val incoming = DatagramPacket(ByteArray(64), 64)
                upstream.receive(incoming)
                upstream.send(DatagramPacket(incoming.data, incoming.length, incoming.socketAddress))
            }.apply { isDaemon = true; start() }
            val server = WarpRoutedSocksServer({ true }) { it.isLoopbackAddress }
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { control ->
                control.soTimeout = 2_000
                val input = DataInputStream(control.getInputStream())
                val output = control.getOutputStream()
                handshake(input, output)
                output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                input.readUnsignedByte()
                val bindAddress = ByteArray(4).also(input::readFully)
                assertTrue(InetAddress.getByAddress(bindAddress).isLoopbackAddress)
                val relayPort = input.readUnsignedShort()

                DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { udpClient ->
                    udpClient.soTimeout = 2_000
                    val frame = byteArrayOf(
                        0, 0, 0, 1, 127, 0, 0, 1,
                        (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(),
                        42, 43,
                    )
                    udpClient.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                    val response = DatagramPacket(ByteArray(64), 64)
                    udpClient.receive(response)
                    assertEquals(42, response.data[10].toInt())
                    assertEquals(43, response.data[11].toInt())

                    val unpinned = DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { other ->
                        other.soTimeout = 150
                        other.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                        val result = DatagramPacket(ByteArray(64), 64)
                        runCatching { other.receive(result) }.isSuccess
                    }
                    assertFalse(unpinned, "A second UDP source endpoint must not join an existing association")
                }
            }
            server.close()
            assertTrue(echoThread.joinResult())
        }
    }

    @Test
    fun `BIND and malformed control requests fail closed`() {
        val server = WarpRoutedSocksServer({ true }) { it.isLoopbackAddress }
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output)
                output.write(byteArrayOf(5, 2, 0, 1, 127, 0, 0, 1, 0, 80))
                output.flush()
                assertEquals(7, input.readUnsignedByte())
            }
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output)
                output.write(byteArrayOf(5, 1, 1, 1, 127, 0, 0, 1, 0, 80))
                output.flush()
                assertEquals(-1, input.read(), "A nonzero SOCKS RSV field must close the client")
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `UDP relay drops nonzero RSV FRAG unsupported ATYP and truncated frames`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 150
            val server = WarpRoutedSocksServer({ true }) { it.isLoopbackAddress }
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { control ->
                    val input = DataInputStream(control.getInputStream())
                    val output = control.getOutputStream()
                    handshake(input, output)
                    output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
                    output.flush()
                    input.readFully(ByteArray(4))
                    input.readFully(ByteArray(4))
                    val relayPort = input.readUnsignedShort()
                    DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { client ->
                        val malformed = listOf(
                            byteArrayOf(1, 0, 0, 1, 127, 0, 0, 1, 0, 53, 1),
                            byteArrayOf(0, 0, 1, 1, 127, 0, 0, 1, 0, 53, 1),
                            byteArrayOf(0, 0, 0, 2, 127, 0, 0, 1, 0, 53, 1),
                            byteArrayOf(0, 0, 0, 1, 127, 0),
                        )
                        malformed.forEach { frame ->
                            client.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                            val packet = DatagramPacket(ByteArray(64), 64)
                            assertFalse(
                                runCatching { upstream.receive(packet) }.isSuccess,
                                "Malformed UDP frames must not reach destinations",
                            )
                        }
                    }
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `server refuses to bind without an active route lease`() {
        val server = WarpRoutedSocksServer({ false })
        try {
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException::class.java) { server.start() }
        } finally {
            server.close()
        }
    }

    @Test
    fun `endpoint is loopback-only and injects only its port`() {
        val endpoint = WarpRoutedSocksEndpoint("127.0.0.1", 43210)
        val config = endpoint.applyToTelegramEngineConfig("{\"socksPort\":1080}")
        assertTrue(config.contains("\"warpSocksPort\":43210"))
        assertTrue(config.contains("\"socksPort\":1080"))
        assertFalse(config.contains("0.0.0.0"))
    }

    private fun handshake(input: DataInputStream, output: java.io.OutputStream) {
        output.write(byteArrayOf(5, 1, 0))
        output.flush()
        assertEquals(5, input.readUnsignedByte())
        assertEquals(0, input.readUnsignedByte())
    }

    private fun connectRequest(port: Int): ByteArray = byteArrayOf(
        5, 1, 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), port.toByte(),
    )

    private fun Thread.joinResult(): Boolean {
        join(TimeUnit.SECONDS.toMillis(2))
        return !isAlive
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
