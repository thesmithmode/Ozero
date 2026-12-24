package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpScopedFullFallbackTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val publicIp = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
    private val domain = "test.example".toByteArray(Charsets.US_ASCII)

    @Test
    fun `full scoped UDP resolves through WARP and retains the client's domain framing`() {
        ServerSocket(0, 1, loopback).use { listener ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { helper ->
                helper.soTimeout = 3000
                val source = DatagramChannel.open()
                source.bind(InetSocketAddress(loopback, 0))
                source.connect(InetSocketAddress(loopback, helper.localPort))
                source.configureBlocking(false)
                val childControl = Socket(loopback, listener.localPort)
                listener.accept().use { peerControl ->
                    val resolverCalls = AtomicInteger()
                    val connector = object : WarpTargetSocketConnector {
                        override val supportsFullFallback = true
                        override fun resolveHostnameOverWarp(host: String): Array<InetAddress> {
                            assertEquals("test.example", host)
                            resolverCalls.incrementAndGet()
                            return arrayOf(publicIp)
                        }

                        override fun connect(
                            target: InetSocketAddress,
                            timeoutMillis: Int,
                        ): WarpTargetSocketConnection =
                            error("No TCP data connection is required for this UDP fixture")

                        override fun openUdpAssociation() = WarpScopedDatagramAssociation(childControl, source)
                    }
                    val worker = CompletableFuture.runAsync {
                        val packet = DatagramPacket(ByteArray(100), 100)
                        helper.receive(packet)
                        val frame = packet.data.copyOf(packet.length)
                        assertArrayEquals(
                            byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + "query".toByteArray(),
                            frame,
                        )
                        val response = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + "answer".toByteArray()
                        helper.send(DatagramPacket(response, response.size, packet.socketAddress))
                    }
                    WarpRoutedSocksServer(
                        routeActive = { true },
                        hostnameResolver = { error("Physical hostname resolution is prohibited") },
                        warpTargetSocketConnector = connector,
                    ).use { server ->
                        val endpoint = server.start()
                        DatagramSocket(InetSocketAddress(loopback, 0)).use { clientUdp ->
                            clientUdp.soTimeout = 3000
                            Socket(loopback, endpoint.port).use { client ->
                                client.soTimeout = 3000
                                val input = authenticate(client, endpoint)
                                val sourcePort = clientUdp.localPort
                                client.getOutputStream().write(
                                    byteArrayOf(
                                        5, 3, 0, 1, 127, 0, 0, 1,
                                        (sourcePort shr 8).toByte(), sourcePort.toByte()
                                    )
                                )
                                val bound = ByteArray(10).also(input::readFully)
                                assertArrayEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1), bound.copyOfRange(0, 8))
                                val relayPort = ByteBuffer.wrap(bound, 8, 2).short.toInt() and 0xffff
                                val prefix = byteArrayOf(0, 0, 0, 3, domain.size.toByte()) + domain + byteArrayOf(0, 53)
                                val frame = prefix + "query".toByteArray()
                                clientUdp.send(DatagramPacket(frame, frame.size, loopback, relayPort))
                                val response = DatagramPacket(ByteArray(100), 100)
                                clientUdp.receive(response)
                                assertArrayEquals(
                                    prefix + "answer".toByteArray(), response.data.copyOf(response.length),
                                )
                                assertEquals(1, resolverCalls.get())
                            }
                        }
                        worker.get(3, TimeUnit.SECONDS)
                    }
                    assertTrue(childControl.isClosed)
                    assertTrue(!source.isOpen)
                    peerControl.soTimeout = 3000
                    assertEquals(-1, peerControl.getInputStream().read())
                }
            }
        }
    }

    @Test
    fun `full scoped TCP resolves through WARP and preserves a request half-close`() {
        ServerSocket(0, 1, loopback).use { peer ->
            val connector = object : WarpTargetSocketConnector {
                override val supportsFullFallback = true
                override fun resolveHostnameOverWarp(host: String): Array<InetAddress> = arrayOf(publicIp)
                override fun connect(target: InetSocketAddress, timeoutMillis: Int): WarpTargetSocketConnection {
                    assertEquals(InetSocketAddress(publicIp, 443), target)
                    return WarpTargetSocketConnection(target, Socket(loopback, peer.localPort))
                }
            }
            val worker = CompletableFuture.runAsync {
                peer.accept().use { socket ->
                    socket.soTimeout = 3000
                    val body = socket.getInputStream().readAllBytes()
                    socket.getOutputStream().write(body + "-reply".toByteArray())
                }
            }
            WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = { error("Physical hostname resolution is prohibited") },
                warpTargetSocketConnector = connector,
            ).use { server ->
                val endpoint = server.start()
                Socket(loopback, endpoint.port).use { client ->
                    client.soTimeout = 3000
                    val input = authenticate(client, endpoint)
                    client.getOutputStream().write(
                        byteArrayOf(5, 1, 0, 3, domain.size.toByte()) + domain + byteArrayOf(1, 187.toByte()),
                    )
                    val response = ByteArray(10).also(input::readFully)
                    assertEquals(0, response[1].toInt())
                    client.getOutputStream().write("request".toByteArray())
                    client.shutdownOutput()
                    assertEquals("request-reply", input.readAllBytes().toString(Charsets.US_ASCII))
                }
                worker.get(3, TimeUnit.SECONDS)
            }
        }
    }

    private fun authenticate(client: Socket, endpoint: WarpRoutedSocksEndpoint): DataInputStream {
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        output.write(byteArrayOf(5, 1, 2))
        assertArrayEquals(byteArrayOf(5, 2), ByteArray(2).also(input::readFully))
        val username = endpoint.username.toByteArray(Charsets.US_ASCII)
        val password = endpoint.password.toByteArray(Charsets.US_ASCII)
        output.write(byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(password.size.toByte()) + password)
        assertArrayEquals(byteArrayOf(1, 0), ByteArray(2).also(input::readFully))
        return input
    }
}
