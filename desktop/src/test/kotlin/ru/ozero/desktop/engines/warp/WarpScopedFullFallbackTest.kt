package ru.ozero.desktop.engines.warp

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.awaitSingleProxyRoute
import ru.ozero.desktop.engines.withFreshRouteLog
import ru.ozero.enginescore.RouteLogs
import ru.ozero.enginescore.RouteNetwork
import ru.ozero.enginescore.RouteOutbound

class WarpScopedFullFallbackTest {
    private val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val publicIp = InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1))
    private val domain = "test.example".toByteArray(Charsets.US_ASCII)

    @Test
    fun `closed UDP control socket never acquires an untracked downstream channel`() {
        val control = Socket().apply { close() }
        val allocated = AtomicInteger()
        val owner = object : ScopedWarpUdpOwner {
            override fun isActive(): Boolean = error("No lease can be consulted")
            override fun onConfirmedReply() = error("No remote reply was received")
            override fun acquire(): WarpScopedDatagramAssociation = error("No remote association can be acquired")
            override fun trackLocal(socket: DatagramSocket) = error("No downstream can be tracked")
            override fun releaseLocal(socket: DatagramSocket) = error("No downstream was acquired")
            override fun releaseRemote(association: WarpScopedDatagramAssociation) = error("No upstream was acquired")
            override fun decode(frame: ByteArray): WarpSocksUdpRequest? = error("No datagram can be decoded")
            override fun resolve(host: String, port: Int): List<InetSocketAddress> =
                error("No destination can be resolved")
            override fun watch(name: String, action: () -> Unit) = error("No watcher can start")
        }
        assertThrows(IOException::class.java) {
            relayScopedWarpUdpAssociation(
                control, DataInputStream(ByteArrayInputStream(byteArrayOf())), 0, owner,
                openDownstream = {
                    allocated.incrementAndGet()
                    error("The closed control socket must fail before opening a channel")
                },
            )
        }
        assertEquals(0, allocated.get())
    }

    @Test
    fun `logged scoped UDP ignores a wrong port and reports WARP only after the matching response`() {
        withFreshRouteLog {
            exerciseUdpSockets { helper, control, source ->
                exerciseScopedUdpRelay(helper, control, source, { RouteLogs.buffer.events.value.size }) { connector ->
                    createLoggedWarpSocksServer({ true }, connector, ipv4Only = true)
                }
            }
            awaitSingleProxyRoute(RouteNetwork.UDP, RouteOutbound.WARP)
        }
    }

    @Test
    fun `full scoped UDP resolves through WARP and retains the client's domain framing`() {
        val confirmed = AtomicInteger()
        exerciseUdpSockets { helper, control, source ->
            exerciseScopedUdpRelay(helper, control, source, confirmed::get) { connector ->
                WarpRoutedSocksServer(
                    routeActive = { true },
                    hostnameResolver = { error("Physical hostname resolution is prohibited") },
                    warpTargetSocketConnector = connector,
                    onConfirmedWarpUdp = { confirmed.incrementAndGet() },
                )
            }
        }
    }

    private fun exerciseUdpSockets(exchange: (DatagramSocket, Socket, DatagramChannel) -> Unit) {
        ServerSocket(0, 1, loopback).use { listener ->
            DatagramSocket(InetSocketAddress(loopback, 0)).use { helper ->
                helper.soTimeout = 3000
                val source = DatagramChannel.open()
                source.bind(InetSocketAddress(loopback, 0))
                source.connect(InetSocketAddress(loopback, helper.localPort))
                source.configureBlocking(false)
                val childControl = Socket(loopback, listener.localPort)
                listener.accept().use { peerControl ->
                    exchange(helper, childControl, source)
                    assertTrue(childControl.isClosed)
                    assertTrue(!source.isOpen)
                    peerControl.soTimeout = 3000
                    assertEquals(-1, peerControl.getInputStream().read())
                }
            }
        }
    }

    private fun exerciseScopedUdpRelay(
        helper: DatagramSocket,
        childControl: Socket,
        source: DatagramChannel,
        confirmationCount: () -> Int,
        openServer: (WarpTargetSocketConnector) -> WarpRoutedSocksServer,
    ) {
        val resolverCalls = AtomicInteger()
        val connector = object : WarpTargetSocketConnector {
            override val supportsFullFallback = true
            override fun resolveHostnameOverWarp(host: String): Array<InetAddress> {
                assertEquals("test.example", host)
                resolverCalls.incrementAndGet()
                return arrayOf(publicIp, InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8)))
            }

            override fun connect(
                target: InetSocketAddress,
                timeoutMillis: Int,
            ): WarpTargetSocketConnection =
                error("No TCP data connection is required for this UDP fixture")

            override fun openUdpAssociation() = WarpScopedDatagramAssociation(childControl, source)
        }
        openServer(connector).use { server ->
            verifyScopedUdpClient(server.start(), resolverCalls, helper, confirmationCount)
        }
        assertEquals(1, confirmationCount())
    }

    private fun receiveHelperQuery(helper: DatagramSocket): DatagramPacket {
        val packet = DatagramPacket(ByteArray(100), 100)
        helper.receive(packet)
        assertArrayEquals(
            byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, 53) + "query".toByteArray(),
            packet.data.copyOf(packet.length),
        )
        return packet
    }

    private fun replyFromHelper(helper: DatagramSocket, query: DatagramPacket, port: Byte) {
        val reply = byteArrayOf(0, 0, 0, 1, 1, 1, 1, 1, 0, port) + "answer".toByteArray()
        helper.send(DatagramPacket(reply, reply.size, query.socketAddress))
    }

    private fun verifyScopedUdpClient(
        endpoint: WarpRoutedSocksEndpoint,
        resolverCalls: AtomicInteger,
        helper: DatagramSocket,
        confirmationCount: () -> Int,
    ) {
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
                val query = receiveHelperQuery(helper)
                assertEquals(0, confirmationCount())
                replyFromHelper(helper, query, 54)
                clientUdp.soTimeout = 300
                assertThrows(SocketTimeoutException::class.java) { clientUdp.receive(response) }
                assertEquals(0, confirmationCount())
                replyFromHelper(helper, query, 53)
                clientUdp.soTimeout = 3000
                clientUdp.receive(response)
                assertArrayEquals(
                    prefix + "answer".toByteArray(), response.data.copyOf(response.length),
                )
                assertEquals(1, resolverCalls.get())
                helper.soTimeout = 300
                assertThrows(SocketTimeoutException::class.java) { helper.receive(query) }
            }
        }
    }

    @Test
    fun `full scoped TCP resolves through WARP and preserves a request half-close`() {
        val confirmed = java.util.concurrent.atomic.AtomicInteger()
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
                onConfirmedWarpTcp = { confirmed.incrementAndGet() },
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
                assertEquals(1, confirmed.get())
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
