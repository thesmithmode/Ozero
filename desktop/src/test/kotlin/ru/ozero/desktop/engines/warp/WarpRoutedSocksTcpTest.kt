package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class WarpRoutedSocksTcpTest {
    @Test
    fun `scoped CONNECT rejects domain names without a separate DNS connection`() {
        val lookups = AtomicInteger()
        val opens = AtomicInteger()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = {
                lookups.incrementAndGet()
                arrayOf(WARP_SOCKS_TEST_LOOPBACK)
            },
            warpTargetSocketConnector = WarpTargetSocketConnector { _, _ ->
                opens.incrementAndGet()
                throw IOException("Unexpected upstream")
            },
        ).use { server ->
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 3_000
                val input = DataInputStream(client.getInputStream())
                handshake(input, client.getOutputStream(), endpoint)
                client.getOutputStream().write(connectDomainRequest("route.example", 443))
                assertArrayEquals(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
            }
        }
        assertEquals(0, lookups.get())
        assertEquals(0, opens.get())
    }

    @Test
    fun `CONNECT rechecks destination permission before opening a socket`() {
        val checks = AtomicInteger()
        val opens = AtomicInteger()
        WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { arrayOf(WARP_SOCKS_TEST_LOOPBACK) },
            destinationAllowed = { checks.incrementAndGet() == 1 },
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
                output.write(warpSocksConnectRequest(443))
                assertArrayEquals(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0), input.readNBytes(10))
            }
        }
        assertEquals(2, checks.get())
        assertEquals(0, opens.get())
    }

    @Test
    fun `TCP CONNECT relays only to permitted destination and closes before route release`() {
        val confirmedWarp = AtomicInteger()
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val routeActive = AtomicBoolean(true)
            val server = WarpRoutedSocksServer(
                routeActive::get,
                hostnameResolver = { error("Numeric IP destinations must not use DNS") },
                destinationAllowed = { it.isLoopbackAddress },
                onConfirmedWarpTcp = { confirmedWarp.incrementAndGet() },
            )
            val endpoint = server.start()
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(upstream.localPort))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0, input.readUnsignedByte())
                input.readFully(ByteArray(8))
                output.write(byteArrayOf(11, 12, 13))
                output.flush()
                assertEquals(11, input.read())
                assertEquals(12, input.read())
                assertEquals(13, input.read())
                assertEquals(0, confirmedWarp.get())
                routeActive.set(false)
                server.close()
                assertEquals(-1, input.read())
            }
            // The upstream echo thread observes the relay close asynchronously.
            upstreamThread.join(5_000)
            assertFalse(upstreamThread.isAlive)
        }
    }

    @Test
    fun `Telegram CONNECT uses the scoped WARP socket connector and closes its flow lease`() {
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val remote = InetAddress.getByName(WARP_SOCKS_TEST_TELEGRAM_ENDPOINT)
            val connectedTarget = AtomicReference<InetSocketAddress?>()
            val leaseCloses = AtomicInteger()
            val server = WarpRoutedSocksServer(
                { true },
                hostnameResolver = { arrayOf(remote) },
                destinationAllowed = { it == remote },
                warpTargetSocketConnector = WarpTargetSocketConnector { target, timeoutMillis ->
                    connectedTarget.set(target)
                    val socket = Socket().apply {
                        connect(InetSocketAddress(WARP_SOCKS_TEST_LOOPBACK, upstream.localPort), timeoutMillis)
                    }
                    WarpTargetSocketConnection(
                        target = target,
                        socket = socket,
                        perSocketClose = AutoCloseable { leaseCloses.incrementAndGet() },
                    )
                },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(warpSocksConnectRequest(remote, WARP_SOCKS_TEST_TELEGRAM_WSS_PORT))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                    output.write(byteArrayOf(51, 52))
                    output.flush()
                    assertEquals(51, input.read())
                    assertEquals(52, input.read())
                }
            } finally {
                server.close()
            }

            assertEquals(InetSocketAddress(remote, WARP_SOCKS_TEST_TELEGRAM_WSS_PORT), connectedTarget.get())
            assertEquals(1, leaseCloses.get())
            assertTrue(upstreamThread.joinWarpSocksTestThread())
        }
    }

    @Test
    fun `WARP socket connector rejects arbitrary TCP destinations without opening a flow lease`() {
        val arbitrary = InetAddress.getByName("1.1.1.1")
        val flowOpens = AtomicInteger()
        val server = WarpRoutedSocksServer(
            { true },
            destinationAllowed = { true },
            warpTargetSocketConnector = WarpTargetSocketConnector { target, _ ->
                if (target.address != InetAddress.getByName(WARP_SOCKS_TEST_TELEGRAM_ENDPOINT) ||
                    target.port != WARP_SOCKS_TEST_TELEGRAM_WSS_PORT
                ) {
                    throw IOException("Only exact Telegram TCP/443 targets can receive a WARP flow lease")
                }
                flowOpens.incrementAndGet()
                error("The arbitrary target must be rejected before socket creation")
            },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(warpSocksConnectRequest(arbitrary, WARP_SOCKS_TEST_TELEGRAM_WSS_PORT))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(4, input.readUnsignedByte())
                input.readFully(ByteArray(8))
            }
        } finally {
            server.close()
        }
        assertEquals(0, flowOpens.get())
    }

    @Test
    fun `TCP CONNECT resolves hostname through injected secure resolver`() {
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer(
                { true },
                hostnameResolver = { hostname ->
                    assertEquals("target.example", hostname)
                    arrayOf(WARP_SOCKS_TEST_LOOPBACK)
                },
                destinationAllowed = { it.isLoopbackAddress },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(connectDomainRequest("target.example", upstream.localPort))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(0, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                    output.write(byteArrayOf(31, 32))
                    output.flush()
                    assertEquals(31, input.read())
                    assertEquals(32, input.read())
                }
                assertTrue(upstreamThread.joinWarpSocksTestThread())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `TCP CONNECT applies destination policy to secure DNS results`() {
        var policyCheckCount = 0
        val server = WarpRoutedSocksServer(
            { true },
            hostnameResolver = { arrayOf(WARP_SOCKS_TEST_LOOPBACK) },
            destinationAllowed = {
                policyCheckCount++
                false
            },
        )
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(connectDomainRequest("rejected.example", 443))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(4, input.readUnsignedByte())
                input.readFully(ByteArray(8))
            }
            assertEquals(1, policyCheckCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun `TCP CONNECT fails closed when the WARP route disappears after hostname resolution`() {
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            var routeActive = true
            var resolverCalled = false
            val server = WarpRoutedSocksServer(
                routeActive = { routeActive },
                hostnameResolver = {
                    resolverCalled = true
                    routeActive = false
                    arrayOf(WARP_SOCKS_TEST_LOOPBACK)
                },
                destinationAllowed = { it.isLoopbackAddress },
            )
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    handshake(input, output, endpoint)
                    output.write(connectDomainRequest("route-loss.example", upstream.localPort))
                    output.flush()

                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(1, input.readUnsignedByte())
                    input.readFully(ByteArray(8))
                }
                assertTrue(resolverCalled)
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `authenticated WARP socket factory relays TCP through the session endpoint`() {
        ServerSocket(0, 1, WARP_SOCKS_TEST_LOOPBACK).use { upstream ->
            val upstreamThread = Thread {
                upstream.accept().use { socket ->
                    socket.getInputStream().copyTo(socket.getOutputStream())
                }
            }.apply {
                isDaemon = true
                start()
            }
            val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
            val endpoint = server.start()
            try {
                val socket = WarpSocksSocketFactory(endpoint.port, endpoint.username, endpoint.password).createSocket()
                socket.use {
                    it.soTimeout = 2_000
                    it.connect(InetSocketAddress("127.0.0.1", upstream.localPort), 2_000)
                    it.getOutputStream().write(byteArrayOf(21, 22))
                    it.getOutputStream().flush()
                    assertEquals(21, it.getInputStream().read())
                    assertEquals(22, it.getInputStream().read())
                }
                assertTrue(upstreamThread.joinWarpSocksTestThread())
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `idle TCP relay resumes traffic then fails closed on a route probe exception`() {
        val active = AtomicBoolean(true)
        val loopback = InetAddress.getByName("127.0.0.1")
        WarpRoutedSocksServer(
            routeActive = {
                check(active.get())
                true
            },
            destinationAllowed = { it.isLoopbackAddress },
        ).use { server ->
            val endpoint = server.start()
            ServerSocket(0, 1, loopback).use { target ->
                target.soTimeout = 3_000
                verifyIdleRelay(endpoint, target, active)
            }
        }
    }

    private fun verifyIdleRelay(endpoint: WarpRoutedSocksEndpoint, target: ServerSocket, active: AtomicBoolean) {
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 3_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            handshake(input, output, endpoint)
            output.write(warpSocksConnectRequest(target.localPort))
            assertEquals(0, input.readNBytes(10)[1].toInt())
            target.accept().use { upstream ->
                upstream.soTimeout = 3_000
                client.soTimeout = 700
                assertThrows(java.net.SocketTimeoutException::class.java) { input.read() }
                client.soTimeout = 3_000
                output.write(11)
                assertEquals(11, upstream.getInputStream().read())
                upstream.getOutputStream().write(22)
                assertEquals(22, input.read())
                active.set(false)
                assertEquals(-1, input.read())
                assertEquals(-1, upstream.getInputStream().read())
            }
        }
    }
}
