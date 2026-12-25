package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class WarpRoutedSocksServerUdpAddressTest {
    @ParameterizedTest
    @ValueSource(strings = ["PROXY.example", "X", "A-b.test"])
    @Suppress("NestedBlockDepth")
    fun `UDP domain request resolves through injected backend and preserves original reply endpoint`(domain: String) {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = SOCKET_TIMEOUT_MS
            val resolverHost = AtomicReference<String?>()
            val echoFailure = AtomicReference<Throwable?>()
            val server = WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = { host ->
                    resolverHost.set(host)
                    arrayOf(LOOPBACK)
                },
                destinationAllowed = { it.isLoopbackAddress },
            )
            val echo = Thread {
                try {
                    val request = DatagramPacket(ByteArray(64), 64)
                    upstream.receive(request)
                    upstream.send(DatagramPacket(request.data, request.length, request.socketAddress))
                } catch (failure: Throwable) {
                    echoFailure.set(failure)
                }
            }.apply {
                isDaemon = true
                start()
            }

            try {
                val endpoint = server.start()
                association(endpoint).use { session ->
                    DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { client ->
                        client.soTimeout = SOCKET_TIMEOUT_MS
                        val host = domain.toByteArray(Charsets.US_ASCII)
                        val payload = byteArrayOf(44)
                        val request = udpDomainFrame(host, upstream.localPort, payload)
                        client.send(DatagramPacket(request, request.size, LOOPBACK, session.relayPort))

                        val response = DatagramPacket(ByteArray(128), 128)
                        client.receive(response)

                        assertEquals(domain.lowercase(), resolverHost.get())
                        assertArrayEquals(
                            udpDomainFrame(host, upstream.localPort, payload),
                            response.data.copyOf(response.length),
                        )
                    }
                }
            } finally {
                server.close()
            }
            echo.join(SOCKET_TIMEOUT_MS.toLong())
            assertFalse(echo.isAlive)
            assertNull(echoFailure.get())
        }
    }

    @Test
    @Suppress("NestedBlockDepth")
    fun `reused UDP buffer preserves longer requests and responses after shorter packets`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = SOCKET_TIMEOUT_MS
            WarpRoutedSocksServer(routeActive = { true }, destinationAllowed = { it.isLoopbackAddress }).use { server ->
                association(server.start()).use { session ->
                    DatagramSocket(0, LOOPBACK).use { client ->
                        client.soTimeout = SOCKET_TIMEOUT_MS
                        val prefix = byteArrayOf(0, 0, 0, 1, 127, 0, 0, 1) + portBytes(upstream.localPort)
                        for (length in listOf(1, 2048, 3, 4096)) {
                            val payload = ByteArray(length) { (it % 251).toByte() }
                            val frame = prefix + payload
                            client.send(DatagramPacket(frame, frame.size, LOOPBACK, session.relayPort))
                            val incoming = DatagramPacket(ByteArray(8192), 8192)
                            upstream.receive(incoming)
                            assertArrayEquals(payload, incoming.data.copyOf(incoming.length))
                            upstream.send(DatagramPacket(payload, payload.size, incoming.socketAddress))
                            val response = DatagramPacket(ByteArray(8192), 8192)
                            client.receive(response)
                            assertArrayEquals(frame, response.data.copyOf(response.length))
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `a UDP request with two DNS answers sends only once`() {
        val other = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))
        DatagramSocket(0, LOOPBACK).use { primary ->
            DatagramSocket(primary.localPort, other).use { secondary ->
                WarpRoutedSocksServer(
                    routeActive = { true },
                    hostnameResolver = { arrayOf(LOOPBACK, other) },
                    destinationAllowed = { it.isLoopbackAddress },
                ).use { server ->
                    verifySingleUdpDestination(server.start(), primary, secondary)
                }
            }
        }
    }

    private fun verifySingleUdpDestination(
        endpoint: WarpRoutedSocksEndpoint,
        primary: DatagramSocket,
        secondary: DatagramSocket,
    ) {
        association(endpoint).use { session ->
            DatagramSocket(0, LOOPBACK).use { client ->
                val frame = udpDomainFrame("test.example".toByteArray(), primary.localPort, byteArrayOf(7))
                client.send(DatagramPacket(frame, frame.size, LOOPBACK, session.relayPort))
                primary.soTimeout = SOCKET_TIMEOUT_MS
                val packet = DatagramPacket(ByteArray(10), 10)
                primary.receive(packet)
                assertArrayEquals(byteArrayOf(7), packet.data.copyOf(packet.length))
                assertNoUdpPacket(secondary)
            }
        }
    }

    @Test
    @Suppress("NestedBlockDepth")
    fun `malformed UDP domain requests are dropped before DNS or route policy`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 200
            val resolveCalls = AtomicInteger()
            val policyCalls = AtomicInteger()
            val server = WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = {
                    resolveCalls.incrementAndGet()
                    arrayOf(LOOPBACK)
                },
                destinationAllowed = {
                    policyCalls.incrementAndGet()
                    true
                },
            )

            try {
                val endpoint = server.start()
                association(endpoint).use { session ->
                    DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { client ->
                        val invalidFrames = listOf(
                            byteArrayOf(0, 0),
                            byteArrayOf(0, 0, 0, 1, 1, 2, 3, 4, 5),
                            byteArrayOf(0, 0, 0, 4, 1, 2, 3, 4, 5),
                            udpDomainFrame(byteArrayOf(-1), 53, byteArrayOf(1)),
                            udpDomainFrame("-start".toByteArray(), 53, byteArrayOf(1)),
                            udpDomainFrame("end-".toByteArray(), 53, byteArrayOf(1)),
                            udpDomainFrame("a..b".toByteArray(), 53, byteArrayOf(1)),
                            udpDomainFrame("a".repeat(64).toByteArray(), 53, byteArrayOf(1)),
                            byteArrayOf(0, 0, 0, 3, 0, 0, 53),
                            byteArrayOf(0, 0, 0, 3, 5, 'x'.code.toByte()),
                            udpDomainFrame("bad!host".toByteArray(), 53, byteArrayOf(1)),
                            udpDomainFrame("proxy.example".toByteArray(), 0, byteArrayOf(1)),
                        )
                        invalidFrames.forEach { frame ->
                            client.send(DatagramPacket(frame, frame.size, LOOPBACK, session.relayPort))
                            assertNoUdpPacket(upstream)
                        }
                    }
                }
            } finally {
                server.close()
            }

            assertEquals(0, resolveCalls.get())
            assertEquals(0, policyCalls.get())
        }
    }

    @Test
    @Suppress("NestedBlockDepth")
    fun `IPv6 UDP targets are parsed and policy checked but not sent through IPv4 relay`() {
        DatagramSocket(0, LOOPBACK).use { upstream ->
            upstream.soTimeout = 200
            val policyAddress = AtomicReference<InetAddress?>()
            val policyChecked = CountDownLatch(1)
            val server = WarpRoutedSocksServer(
                routeActive = { true },
                hostnameResolver = { error("IPv6 literal must not use DNS") },
                destinationAllowed = { address ->
                    policyAddress.set(address)
                    policyChecked.countDown()
                    true
                },
            )

            try {
                val endpoint = server.start()
                association(endpoint).use { session ->
                    DatagramSocket(InetSocketAddress(LOOPBACK, 0)).use { client ->
                        val address = InetAddress.getByName("::1").address
                        val request = byteArrayOf(0, 0, 0, 4) + address + portBytes(upstream.localPort) + byteArrayOf(7)
                        client.send(DatagramPacket(request, request.size, LOOPBACK, session.relayPort))

                        assertTrue(policyChecked.await(SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS))
                        assertNoUdpPacket(upstream)
                        assertTrue(policyAddress.get() is Inet6Address)
                    }
                }
            } finally {
                server.close()
            }
        }
    }

    @Test
    fun `control EOF releases the UDP relay while the server remains available`() {
        WarpRoutedSocksServer(routeActive = { true }).use { server ->
            val endpoint = server.start()
            association(endpoint).use { session ->
                session.control.shutdownOutput()
                assertEquals(-1, session.control.getInputStream().read())
                DatagramSocket(session.relayPort, LOOPBACK).use { assertTrue(it.isBound) }
            }
            association(endpoint).use { assertTrue(it.control.isConnected) }
        }
    }

    @Test
    fun `UDP mapping limit evicts the oldest destination and permits new requests`() {
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            destinationAllowed = { it.isLoopbackAddress },
        )
        server.use {
            association(server.start()).use { session ->
                DatagramSocket(0, LOOPBACK).use { client ->
                    verifyMappingLimit(client, session.relayPort)
                }
            }
        }
    }

    private fun verifyMappingLimit(client: DatagramSocket, relayPort: Int) {
        val used = mutableSetOf<Int>()
        fun send(target: DatagramSocket, value: Byte) {
            val frame = byteArrayOf(0, 0, 0, 1) + LOOPBACK.address + portBytes(target.localPort) + value
            client.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
        }
        fun verify(target: DatagramSocket, expected: Byte): java.net.SocketAddress {
            target.soTimeout = SOCKET_TIMEOUT_MS
            val packet = DatagramPacket(ByteArray(2), 2)
            target.receive(packet)
            assertArrayEquals(byteArrayOf(expected), packet.data.copyOf(packet.length))
            return packet.socketAddress
        }
        DatagramSocket(0, LOOPBACK).use { extra ->
            DatagramSocket(0, LOOPBACK).use { first ->
                used += first.localPort
                send(first, 1)
                val relayAddress = verify(first, 1)
                fillMappings(used, ::send) { socket, value -> verify(socket, value) }
                send(extra, 3)
                verify(extra, 3)
                first.send(DatagramPacket(byteArrayOf(99), 1, relayAddress))
                assertNoUdpPacket(client)
                send(first, 4)
                verify(first, 4)
            }
        }
    }

    private fun fillMappings(
        used: MutableSet<Int>,
        send: (DatagramSocket, Byte) -> Unit,
        verify: (DatagramSocket, Byte) -> Unit,
    ) {
        repeat(512) {
            DatagramSocket(0, LOOPBACK).use { next ->
                send(next, 2)
                verify(next, 2)
                used += next.localPort
            }
            if (used.size == 256) return
        }
        error("Unable to allocate 256 distinct loopback ports")
    }

    @Test
    fun `route loss during UDP resolution drops the request and terminates the association`() {
        val revoked = ThreadLocal.withInitial { false }
        val server = WarpRoutedSocksServer(
            routeActive = { !revoked.get() },
            hostnameResolver = {
                revoked.set(true)
                arrayOf(LOOPBACK)
            },
            destinationAllowed = { it.isLoopbackAddress },
        )
        server.use {
            association(server.start()).use { session ->
                DatagramSocket(0, LOOPBACK).use { peer ->
                    val frame = udpDomainFrame("test.example".toByteArray(), peer.localPort, byteArrayOf(1))
                    peer.send(DatagramPacket(frame, frame.size, LOOPBACK, session.relayPort))
                    assertEquals(-1, session.control.getInputStream().read())
                    assertNoUdpPacket(peer)
                }
            }
        }
    }

    @Test
    fun `UDP reply is not forwarded if the route expires after sending the request`() {
        val afterResolution = ThreadLocal.withInitial { 0 }
        val replySent = CountDownLatch(1)
        val server = WarpRoutedSocksServer(
            routeActive = {
                val stage = afterResolution.get()
                if (stage > 0) afterResolution.set(stage + 1)
                when (stage) {
                    0, 1 -> true
                    2 -> replySent.await(SOCKET_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
                    else -> false
                }
            },
            hostnameResolver = {
                afterResolution.set(1)
                arrayOf(LOOPBACK)
            },
            destinationAllowed = { it.isLoopbackAddress },
        )
        server.use {
            association(server.start()).use { session ->
                DatagramSocket(0, LOOPBACK).use { client ->
                    sendReply(client, session.relayPort)
                    replySent.countDown()
                    assertEquals(-1, session.control.getInputStream().read())
                    assertNoUdpPacket(client)
                }
            }
        }
    }

    private fun sendReply(client: DatagramSocket, relayPort: Int) {
        DatagramSocket(0, LOOPBACK).use { peer ->
            peer.soTimeout = SOCKET_TIMEOUT_MS
            val frame = udpDomainFrame("test.example".toByteArray(), peer.localPort, byteArrayOf(9))
            client.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
            val request = DatagramPacket(ByteArray(8), 8)
            peer.receive(request)
            assertEquals(1, request.length)
            assertEquals(9, request.data[0].toInt())
            peer.send(request)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `a different loopback source cannot claim the UDP association`() {
        val server = WarpRoutedSocksServer(
            routeActive = { true },
            hostnameResolver = { arrayOf(LOOPBACK) },
            destinationAllowed = { it.isLoopbackAddress },
        )
        server.use {
            association(server.start()).use { session ->
                verifyLoopbackPeer(session.relayPort)
            }
        }
    }

    private fun verifyLoopbackPeer(relayPort: Int) {
        DatagramSocket(0, LOOPBACK).use { client ->
            client.soTimeout = SOCKET_TIMEOUT_MS
            DatagramSocket(0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 2))).use { other ->
                val frame = udpDomainFrame("test.example".toByteArray(), client.localPort, byteArrayOf(1))
                other.send(DatagramPacket(frame, frame.size, LOOPBACK, relayPort))
                sendReply(client, relayPort)
                val response = DatagramPacket(ByteArray(128), 128)
                client.receive(response)
                assertEquals(9, response.data[response.length - 1].toInt())
            }
        }
    }

    private fun association(endpoint: WarpRoutedSocksEndpoint): UdpAssociation {
        val control = Socket(endpoint.host, endpoint.port).apply { soTimeout = SOCKET_TIMEOUT_MS }
        try {
            val input = DataInputStream(control.getInputStream())
            val output = control.getOutputStream()
            output.write(byteArrayOf(5, 1, 2))
            output.flush()
            check(input.readUnsignedByte() == 5 && input.readUnsignedByte() == 2)
            val username = endpoint.username.toByteArray(Charsets.US_ASCII)
            val password = endpoint.password.toByteArray(Charsets.US_ASCII)
            output.write(
                byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(password.size.toByte()) + password,
            )
            output.flush()
            check(input.readUnsignedByte() == 1 && input.readUnsignedByte() == 0)
            output.write(byteArrayOf(5, 3, 0, 1, 127, 0, 0, 1, 0, 0))
            output.flush()
            val reply = ByteArray(10).also(input::readFully)
            check(reply[1].toInt() == 0)
            val relayPort = ((reply[8].toInt() and 0xff) shl 8) or (reply[9].toInt() and 0xff)
            return UdpAssociation(control, relayPort)
        } catch (failure: Throwable) {
            control.close()
            throw failure
        }
    }

    private fun udpDomainFrame(host: ByteArray, port: Int, payload: ByteArray): ByteArray =
        byteArrayOf(0, 0, 0, 3, host.size.toByte()) + host + portBytes(port) + payload

    private fun portBytes(port: Int): ByteArray = byteArrayOf((port shr 8).toByte(), port.toByte())

    private fun assertNoUdpPacket(socket: DatagramSocket) {
        socket.soTimeout = 150
        val packet = DatagramPacket(ByteArray(128), 128)
        assertFalse(
            try {
                socket.receive(packet)
                true
            } catch (_: SocketTimeoutException) {
                false
            },
        )
    }

    private data class UdpAssociation(val control: Socket, val relayPort: Int) : AutoCloseable {
        override fun close() {
            control.close()
        }
    }

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        const val SOCKET_TIMEOUT_MS = 2_000
    }
}
