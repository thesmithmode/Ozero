package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class WarpRoutedSocksUdpTest {
    @Test
    fun `scoped connector rejects UDP instead of relaying outside its route`() {
        val opens = AtomicInteger()
        WarpRoutedSocksServer(
            routeActive = { true },
            warpTargetSocketConnector = WarpTargetSocketConnector { _, _ ->
                opens.incrementAndGet()
                throw IOException("Unexpected upstream")
            },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(0).apply { this[1] = 3 })
                assertArrayEquals(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
            }
        }
        assertEquals(0, opens.get())
    }

    @Test
    fun `UDP rejects malformed domains before resolution and keeps serving the pinned client`() {
        val resolutions = java.util.concurrent.ConcurrentLinkedQueue<String>()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { host ->
                resolutions.add(host)
                arrayOf(WARP_SOCKS_TEST_LOOPBACK)
            },
            destinationAllowed = { it == WARP_SOCKS_TEST_LOOPBACK },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { control ->
                control.soTimeout = 3_000
                val input = DataInputStream(control.getInputStream())
                val output = control.getOutputStream()
                handshake(input, output, endpoint)
                DatagramSocket(0, WARP_SOCKS_TEST_LOOPBACK).use { source ->
                    val associate = warpSocksConnectRequest(source.localPort)
                    associate[1] = 3
                    associate.fill(0, 4, 8)
                    output.write(associate)
                    assertArrayEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1), input.readNBytes(8))
                    val relay = InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, input.readUnsignedShort())
                    verifyUdpFrames(source, relay)
                }
            }
        }
        assertEquals(listOf("valid-host.example", "valid-host.example"), resolutions.toList())
    }

    private fun verifyUdpFrames(source: DatagramSocket, relay: InetSocketAddress) {
        DatagramSocket(0, WARP_SOCKS_TEST_LOOPBACK).use { target ->
            target.soTimeout = 3_000
            fun domain(name: String) = connectDomainRequest(name, target.localPort).apply { fill(0, 0, 2) }
            val valid = domain("valid-host.example")
            val invalid = listOf(
                valid.clone().apply { this[1] = 1 },
                valid.clone().apply { this[4] = 0 },
                valid.clone().apply { this[4] = 254.toByte() },
                valid.clone().apply { this[4] = 253.toByte() },
                domain("bad-host.example."),
                domain("bad_host.example"),
                byteArrayOf(0, 0, 0, 4) + ByteArray(15),
            )
            invalid.forEach { frame -> source.send(DatagramPacket(frame, frame.size, relay)) }
            for (payload in listOf(17, 18)) {
                val frame = valid + payload.toByte()
                source.send(DatagramPacket(frame, frame.size, relay))
                val request = DatagramPacket(ByteArray(64), 64)
                target.receive(request)
                assertEquals(relay, request.socketAddress)
                assertArrayEquals(byteArrayOf(payload.toByte()), request.data.copyOf(request.length))
            }
        }
    }

    @Test
    fun `UDP source address comparison canonicalizes IPv4 mapped peers`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val mappedBytes = ByteArray(16).apply {
            this[10] = 0xff.toByte()
            this[11] = 0xff.toByte()
            this[12] = 127
            this[15] = 1
        }
        val mapped = Inet6Address.getByAddress(null, mappedBytes, 0)
        val ipv6Loopback = Inet6Address.getByAddress(null, ByteArray(16).apply { this[15] = 1 }, 0)

        val partial = Inet6Address.getByAddress(null, mappedBytes.clone().apply { this[11] = 0 }, 0)
        assertFalse(sameWarpSocksAddress(ipv4, partial))
        assertTrue(sameWarpSocksAddress(ipv4, mapped))
        assertTrue(normalizeWarpSocksAddress(mapped).isLoopbackAddress)
        assertFalse(sameWarpSocksAddress(ipv4, ipv6Loopback))
        assertEquals(ipv6Loopback, normalizeWarpSocksAddress(ipv6Loopback))
    }

    @Test
    fun `UDP ASSOCIATE pins the client endpoint and relays a permitted datagram`() {
        val confirmed = AtomicInteger()
        DatagramSocket(0, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            upstream.soTimeout = 2_000
            val echoThread = Thread {
                val incoming = DatagramPacket(ByteArray(64), 64)
                upstream.receive(incoming)
                upstream.send(DatagramPacket(incoming.data, incoming.length, incoming.socketAddress))
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer(
                { true },
                destinationAllowed = { it.isLoopbackAddress },
                onConfirmedWarpUdp = { confirmed.incrementAndGet() },
            )
            val endpoint = server.start()
            verifyPinnedUdpRelay(endpoint, upstream)
            server.close()
            assertEquals(0, confirmed.get())
            assertTrue(echoThread.joinWarpSocksTestThread())
        }
    }

    @Test
    fun `UDP ASSOCIATE never forwards destinations rejected by route policy`() {
        DatagramSocket(0, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            upstream.soTimeout = 200
            val policyEvaluated = CountDownLatch(1)
            val server = WarpRoutedSocksServer(
                { true },
                destinationAllowed = {
                    policyEvaluated.countDown()
                    false
                },
            )
            val endpoint = server.start()
            try {
                verifyPolicyRejectedUdpDestination(endpoint, upstream, policyEvaluated)
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `UDP ASSOCIATE enforces the requested nonzero client port`() {
        DatagramSocket(0, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            upstream.soTimeout = 2_000
            val echoThread = Thread {
                val request = DatagramPacket(ByteArray(64), 64)
                upstream.receive(request)
                upstream.send(DatagramPacket(request.data, request.length, request.socketAddress))
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
            val endpoint = server.start()
            try {
                DatagramSocket(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, 0)).use { udpClient ->
                    udpClient.soTimeout = 2_000
                    verifyRequestedUdpClientPort(endpoint, udpClient, upstream)
                }
                assertTrue(echoThread.joinWarpSocksTestThread())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `UDP relay drops nonzero RSV FRAG unsupported ATYP and truncated frames`() {
        DatagramSocket(0, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            upstream.soTimeout = 150
            val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
            val endpoint = server.start()
            try {
                verifyMalformedUdpFrames(endpoint, upstream)
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `UDP refuses an unrelated client address or hostname before allocating a relay`() {
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { error("unexpected lookup") },
        ).use { server ->
            val endpoint = server.start()
            for (request in listOf(
                connectDomainRequest("peer.example", 1234),
                warpSocksConnectRequest(InetAddress.getByName("192.0.2.1"), 1234),
                byteArrayOf(5, 1, 0, 4) + InetAddress.getByName("2001:db8::1").address + byteArrayOf(1, 2),
            )) {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 3_000
                    val input = DataInputStream(client.getInputStream())
                    handshake(input, client.getOutputStream(), endpoint)
                    client.getOutputStream().write(request.apply { this[1] = 3 })
                    assertArrayEquals(byteArrayOf(5, 8, 0, 1) + ByteArray(6), input.readNBytes(10))
                    assertEquals(-1, input.read())
                }
            }
        }
    }

    @Test
    fun `UDP preserves original domain framing and releases relay when control sends data`() {
        val loopback = InetAddress.getByName("127.0.0.1")
        val resolved = AtomicReference<String>()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { host ->
                resolved.set(host)
                arrayOf(InetAddress.getByName("::1"), loopback)
            },
            destinationAllowed = { it.isLoopbackAddress },
        ).use { server ->
            val endpoint = server.start()
            DatagramSocket(0, loopback).use { upstream ->
                upstream.soTimeout = 3_000
                verifyDomainRelay(endpoint, loopback, upstream, resolved)
            }
        }
    }

    private fun verifyDomainRelay(
        endpoint: WarpRoutedSocksEndpoint,
        loopback: InetAddress,
        upstream: DatagramSocket,
        resolved: AtomicReference<String>,
    ) {
        DatagramSocket(0, loopback).use { source ->
            source.soTimeout = 3_000
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(source.localPort).apply { this[1] = 3 })
                assertArrayEquals(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1), input.readNBytes(8))
                val relay = InetSocketAddress(loopback, input.readUnsignedShort())
                val header = connectDomainRequest("Relay.Example", upstream.localPort).apply {
                    this[0] = 0
                    this[1] = 0
                }
                val frame = header + byteArrayOf(12, 34)
                source.send(DatagramPacket(frame, frame.size, relay))
                val request = DatagramPacket(ByteArray(128), 128)
                upstream.receive(request)
                assertArrayEquals(byteArrayOf(12, 34), request.data.copyOf(request.length))
                assertEquals("relay.example", resolved.get())
                upstream.send(DatagramPacket(byteArrayOf(56), 1, request.socketAddress))
                val response = DatagramPacket(ByteArray(128), 128)
                source.receive(response)
                assertArrayEquals(header + byteArrayOf(56), response.data.copyOf(response.length))
                output.write(1)
                assertEquals(-1, input.read())
                DatagramSocket(relay).use { assertEquals(relay.port, it.localPort) }
            }
        }
    }

    private fun verifyPinnedUdpRelay(endpoint: WarpRoutedSocksEndpoint, upstream: DatagramSocket) {
        Socket(endpoint.host, endpoint.port).use { control ->
            control.soTimeout = 2_000
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            handshake(input, output, endpoint)
            output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            assertEquals(5, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            val bindAddress = ByteArray(4).also(input::readFully)
            assertTrue(
                InetAddress.getByAddress(bindAddress).isLoopbackAddress,
                "UDP relay must advertise its IPv4 loopback address: ${bindAddress.contentToString()}",
            )
            val relayPort = input.readUnsignedShort()

            DatagramSocket(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, 0)).use { udpClient ->
                udpClient.soTimeout = 2_000
                val frame = byteArrayOf(
                    0, 0, 0, 1, 127, 0, 0, 1,
                    (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(),
                    42, 43,
                )
                udpClient.send(DatagramPacket(frame, frame.size, WARP_SOCKS_TEST_LOOPBACK, relayPort))
                val response = DatagramPacket(ByteArray(64), 64)
                udpClient.receive(response)
                assertArrayEquals(
                    byteArrayOf(
                        0, 0, 0, 1, 127, 0, 0, 1,
                        (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(), 42, 43,
                    ),
                    response.data.copyOf(response.length),
                )

                val unpinned = DatagramSocket(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, 0)).use { other ->
                    other.soTimeout = 150
                    other.send(DatagramPacket(frame, frame.size, WARP_SOCKS_TEST_LOOPBACK, relayPort))
                    val result = DatagramPacket(ByteArray(64), 64)
                    runCatching { other.receive(result) }.isSuccess
                }
                assertFalse(unpinned, "A second UDP source endpoint must not join an existing association")
            }
        }
    }

    private fun verifyPolicyRejectedUdpDestination(
        endpoint: WarpRoutedSocksEndpoint,
        upstream: DatagramSocket,
        policyEvaluated: CountDownLatch,
    ) {
        Socket(endpoint.host, endpoint.port).use { control ->
            control.soTimeout = 2_000
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            handshake(input, output, endpoint)
            output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            assertEquals(5, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
            assertEquals(1, input.readUnsignedByte())
            input.readFully(ByteArray(4))
            val relayPort = input.readUnsignedShort()

            DatagramSocket(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, 0)).use { udpClient ->
                val frame = byteArrayOf(
                    0, 0, 0, 1, 127, 0, 0, 1,
                    (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(), 42,
                )
                udpClient.send(DatagramPacket(frame, frame.size, WARP_SOCKS_TEST_LOOPBACK, relayPort))
            }

            assertTrue(policyEvaluated.await(1, TimeUnit.SECONDS))
            val forwarded = runCatching { upstream.receive(DatagramPacket(ByteArray(64), 64)) }
            assertFalse(forwarded.isSuccess, "A policy-rejected UDP destination must not be forwarded")
        }
    }

    private fun verifyRequestedUdpClientPort(
        endpoint: WarpRoutedSocksEndpoint,
        udpClient: DatagramSocket,
        upstream: DatagramSocket,
    ) {
        Socket(endpoint.host, endpoint.port).use { control ->
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            handshake(input, output, endpoint)
            val localPort = udpClient.localPort
            output.write(
                byteArrayOf(
                    5, 3, 0, 1, 127, 0, 0, 1,
                    (localPort shr 8).toByte(), localPort.toByte(),
                )
            )
            output.flush()
            input.readFully(ByteArray(4))
            input.readFully(ByteArray(4))
            val relayPort = input.readUnsignedShort()
            val frame = byteArrayOf(
                0, 0, 0, 1, 127, 0, 0, 1,
                (upstream.localPort shr 8).toByte(), upstream.localPort.toByte(), 77,
            )

            DatagramSocket(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, 0)).use { wrongPortClient ->
                wrongPortClient.soTimeout = 150
                wrongPortClient.send(DatagramPacket(frame, frame.size, WARP_SOCKS_TEST_LOOPBACK, relayPort))
                val packet = DatagramPacket(ByteArray(64), 64)
                assertFalse(
                    runCatching { wrongPortClient.receive(packet) }.isSuccess,
                    "A UDP packet from the wrong requested client port must not receive a reply",
                )
            }

            udpClient.send(DatagramPacket(frame, frame.size, WARP_SOCKS_TEST_LOOPBACK, relayPort))
            val response = DatagramPacket(ByteArray(64), 64)
            udpClient.receive(response)
            assertEquals(77, response.data[10].toInt())
        }
    }

    private fun verifyMalformedUdpFrames(endpoint: WarpRoutedSocksEndpoint, upstream: DatagramSocket) {
        Socket(endpoint.host, endpoint.port).use { control ->
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            handshake(input, output, endpoint)
            output.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            output.flush()
            input.readFully(ByteArray(4))
            input.readFully(ByteArray(4))
            val relayPort = input.readUnsignedShort()
            DatagramSocket(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, 0)).use { client ->
                val malformed = listOf(
                    byteArrayOf(1, 0, 0, 1, 127, 0, 0, 1, 0, 53, 1),
                    byteArrayOf(0, 0, 1, 1, 127, 0, 0, 1, 0, 53, 1),
                    byteArrayOf(0, 0, 0, 2, 127, 0, 0, 1, 0, 53, 1),
                    byteArrayOf(0, 0, 0, 1, 127, 0),
                )
                malformed.forEach { frame ->
                    client.send(DatagramPacket(frame, frame.size, WARP_SOCKS_TEST_LOOPBACK, relayPort))
                    val packet = DatagramPacket(ByteArray(64), 64)
                    assertFalse(
                        runCatching { upstream.receive(packet) }.isSuccess,
                        "Malformed UDP frames must not reach destinations",
                    )
                }
            }
        }
    }
}
