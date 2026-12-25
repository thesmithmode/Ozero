package ru.ozero.desktop.vpn.linux

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxTelegramUnderlayRelayTest {
    @Test
    fun `full fallback request is explicit and cannot be applied to physical underlay`() {
        val parent = "11111111-1111-4111-8111-111111111111"
        val request = LinuxTelegramUnderlayRelay.buildStartRequest(
            1000, "warp-full-egress", 439, parent, "ozero-warp-lab", fullFallbackIpv6 = false,
        )
        assertTrue(request.getBoolean("fullFallback"))
        assertFalse(request.getBoolean("ipv6Enabled"))
        assertEquals(parent, request.getString("parentLeaseId"))
        assertThrows(IllegalArgumentException::class.java) {
            LinuxTelegramUnderlayRelay.buildStartRequest(
                1000, "tgwss-underlay", 438, null, null, fullFallbackIpv6 = true,
            )
        }
    }

    @Test
    fun `default socket connect allows the bounded handshake budget instead of one millisecond`() {
        assertEquals(5_000, LinuxTelegramUnderlayRelay.underlayConnectTimeoutMillis(0))
        assertEquals(250, LinuxTelegramUnderlayRelay.underlayConnectTimeoutMillis(250))
        assertEquals(5_000, LinuxTelegramUnderlayRelay.underlayConnectTimeoutMillis(10_000))
    }

    @Test
    fun `WARP egress request carries exact owner mark parent and interface fields`() {
        val request = LinuxTelegramUnderlayRelay.buildStartRequest(
            ownerUid = 1000,
            mode = "warp-full-egress",
            socketMark = 439,
            parentLeaseId = "12345678-1234-4234-8234-123456789abc",
            interfaceName = "ozero-warp0",
            fullFallbackIpv6 = false,
        )

        assertEquals(1, request.getInt("version"))
        assertEquals("warp-full-egress", request.getString("mode"))
        assertEquals(1000, request.getInt("ownerUid"))
        assertEquals(439, request.getInt("socketMark"))
        assertEquals("12345678-1234-4234-8234-123456789abc", request.getString("parentLeaseId"))
        assertEquals("ozero-warp0", request.getString("interfaceName"))
        assertEquals(8, request.length())
    }

    @Test
    fun `WARP egress request rejects mismatched mark and malformed parent lease`() {
        assertThrows(IllegalArgumentException::class.java) {
            LinuxTelegramUnderlayRelay.buildStartRequest(
                1000,
                "warp-full-egress",
                438,
                "12345678-1234-4234-8234-123456789abc",
                "ozero-warp0",
                false,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LinuxTelegramUnderlayRelay.buildStartRequest(
                1000,
                "warp-full-egress",
                439,
                "invalid",
                "ozero-warp0",
                false,
            )
        }
    }

    @Test
    fun `WARP route lease stop can be retried after broker cleanup failure`() {
        var stopCalls = 0
        val lease = LinuxHelperSessionLease(
            "12345678-1234-4234-8234-123456789abc",
            LinuxHelperReady(ready = "READY", port = 12345, token = ByteArray(32)),
            CompletableFuture(),
        ) {
            stopCalls++
            if (stopCalls == 1) throw LinuxHelperBrokerException("route cleanup failed")
        }
        val session = LinuxTelegramUnderlayRelay.Session(lease, 12345, ByteArray(32))

        assertThrows(IOException::class.java) { session.close() }
        session.close()

        assertEquals(2, stopCalls)
    }

    @Test
    fun `readiness parser accepts only valid loopback relay metadata`() {
        val token = ByteArray(32) { it.toByte() }
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
        val line = "READY 43210 $encoded".toByteArray(StandardCharsets.US_ASCII)

        val parsed = LinuxTelegramUnderlayRelay.parseReady(line)

        assertEquals(43210, parsed.first)
        assertArrayEquals(token, parsed.second)
        assertArrayEquals(ByteArray(line.size), line)
        parsed.second.fill(0)
        assertArrayEquals(ByteArray(token.size), parsed.second)
    }

    @Test
    fun `readiness parser rejects invalid ports and credentials`() {
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 0 ${"A".repeat(43)}".toByteArray(StandardCharsets.US_ASCII))
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady(
                "READY 65536 ${"A".repeat(43)}".toByteArray(StandardCharsets.US_ASCII),
            )
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady("READY 43210 short".toByteArray(StandardCharsets.US_ASCII))
        }
        assertThrows(IOException::class.java) {
            LinuxTelegramUnderlayRelay.parseReady(
                "READY 43210 ${"!".repeat(43)}".toByteArray(StandardCharsets.US_ASCII),
            )
        }
    }

    @Test
    fun `authenticated WARP socket request negotiates only the Telegram endpoint and accepts IPv4 reply`() {
        val token = ByteArray(32) { (it + 1).toByte() }
        val handshake = runSocksHandshake(
            reply = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0),
        ) { session ->
            session.connectWarpTarget(
                InetSocketAddress(InetAddress.getByName("149.154.175.50"), 443),
                timeoutMillis = 0,
            ).use { socket ->
                assertEquals(0, socket.soTimeout)
            }
        }

        assertArrayEquals(byteArrayOf(5, 1, 2), handshake.greeting)
        assertEquals(1, handshake.authentication[0].toInt())
        assertEquals("ozero-tgwss".length, handshake.authentication[1].toInt() and 0xff)
        assertArrayEquals("ozero-tgwss".toByteArray(), handshake.authentication.copyOfRange(2, 13))
        assertEquals(token.toList(), handshake.authentication.copyOfRange(14, 46).toList())
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 175.toByte(), 50, 1, 0xBB.toByte()),
            handshake.connectRequest,
        )
    }

    @Test
    fun `SOCKS negotiation rejects an invalid address type and closes the socket`() {
        val serverFailure = runSocksHandshake(
            reply = byteArrayOf(5, 0, 0, 2),
            expectConnectFailure = true,
        ) { session ->
            val failure = assertThrows(IOException::class.java) {
                session.connectWarpTarget(
                    InetSocketAddress(InetAddress.getByName("149.154.175.50"), 443),
                    timeoutMillis = 100,
                )
            }
            assertEquals("Linux TGWSS helper returned an invalid SOCKS address", failure.message)
        }

        assertArrayEquals(byteArrayOf(5, 1, 2), serverFailure.greeting)
        assertEquals(1, serverFailure.authentication[0].toInt())
        assertEquals(32, serverFailure.authentication[13].toInt() and 0xff)
    }

    @Test
    fun `SOCKS negotiation reports an early helper close while reading the reply header`() {
        runSocksHandshake(reply = byteArrayOf(), expectConnectFailure = true) { session ->
            val failure = assertThrows(IOException::class.java) {
                session.connectWarpTarget(
                    InetSocketAddress(InetAddress.getByName("149.154.175.50"), 443),
                    timeoutMillis = 100,
                )
            }

            assertEquals("Linux TGWSS helper closed during SOCKS negotiation", failure.message)
        }
    }

    @Test
    fun `WARP target validation rejects unresolved non Telegram and non TLS destinations before connecting`() {
        val session = newSession(12345)

        listOf(
            InetSocketAddress.createUnresolved("149.154.175.50", 443),
            InetSocketAddress(InetAddress.getByName("149.154.175.50"), 80),
            InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443),
            InetSocketAddress(InetAddress.getByName("2001:4860:4860::8888"), 443),
        ).forEach { target ->
            assertThrows(IOException::class.java) { session.connectWarpTarget(target, 100) }
        }
    }

    @Test
    fun `pinned DNS is accepted through WARP but rejected by the physical underlay`() {
        val target = InetSocketAddress(InetAddress.getByName("1.1.1.1"), 443)
        val session = newSession(12345)
        assertThrows(IllegalArgumentException::class.java) {
            session.socketFactory().createSocket(target.address, target.port)
        }
        val handshake = runSocksHandshake(
            reply = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0),
        ) { relay ->
            relay.connectWarpTarget(target, 100).close()
        }
        assertArrayEquals(
            byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 1, 0xBB.toByte()),
            handshake.connectRequest,
        )
    }

    @Test
    fun `full fallback UDP negotiates the exact local source port and relays real framed packets`() {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        DatagramSocket(0, loopback).use { peer ->
            peer.soTimeout = 3_000
            val port = peer.localPort
            var actualSource = 0
            val handshake = runSocksHandshake(
                reply = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (port shr 8).toByte(), port.toByte()),
                fullFallbackIpv6 = true,
            ) { session ->
                session.openFullWarpUdpAssociation().use { association ->
                    check(!association.channel.isBlocking)
                    actualSource = (association.channel.localAddress as InetSocketAddress).port
                    val message = byteArrayOf(0, 0, 0, 1, 93, 184.toByte(), 216.toByte(), 34, 0x46, 0xA0.toByte(), 7)
                    assertEquals(message.size, association.channel.write(ByteBuffer.wrap(message)))
                    val received = DatagramPacket(ByteArray(128), 128)
                    peer.receive(received)
                    assertEquals(actualSource, received.port)
                    assertArrayEquals(message, received.data.copyOf(received.length))
                    val reply = message + byteArrayOf(8, 9, 10)
                    peer.send(DatagramPacket(reply, reply.size, received.socketAddress))
                    Selector.open().use { selector ->
                        association.channel.register(selector, SelectionKey.OP_READ)
                        assertTrue(selector.select(3_000) > 0)
                        val result = ByteBuffer.allocate(128)
                        assertEquals(reply.size, association.channel.read(result))
                        assertArrayEquals(reply, result.array().copyOf(result.position()))
                    }
                }
            }
            assertArrayEquals(
                byteArrayOf(5, 3, 0, 1, 127, 0, 0, 1, (actualSource shr 8).toByte(), actualSource.toByte()),
                handshake.connectRequest,
            )
            assertEquals(32, handshake.authentication[13].toInt() and 0xff)
            // The association was closed, not retained until the session is torn down.
            DatagramSocket(actualSource, loopback).use { assertTrue(it.isBound) }
        }
    }

    @Test
    fun `invalid full UDP helper endpoint aborts the control and releases its bound local port`() {
        val cases = listOf(
            byteArrayOf(5, 0, 0, 1, 192.toByte(), 0, 2, 1, 1, 2) to IOException::class.java,
            byteArrayOf(5, 5, 0, 1, 127, 0, 0, 1, 1, 2) to IOException::class.java,
            byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0) to IllegalStateException::class.java,
        )
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        for ((reply, expectedFailure) in cases) {
            val handshake = runSocksHandshake(reply = reply, fullFallbackIpv6 = true) { session ->
                assertThrows(expectedFailure) { session.openFullWarpUdpAssociation() }
            }
            val request = handshake.connectRequest
            assertArrayEquals(byteArrayOf(5, 3, 0, 1, 127, 0, 0, 1), request.copyOfRange(0, 8))
            val port = ((request[8].toInt() and 0xff) shl 8) or (request[9].toInt() and 0xff)
            assertTrue(port > 0)
            DatagramSocket(port, loopback).use { assertTrue(it.isBound) }
        }
    }

    @Test
    fun `full fallback IPv4-only mode refuses IPv6 and printable DNS auth uses the exact session secret`() {
        newSession(12345, fullFallbackIpv6 = false).use { session ->
            assertThrows(IllegalStateException::class.java) {
                session.connectFullWarpTarget(InetSocketAddress(InetAddress.getByName("2606:4700:4700::1111"), 443), 1)
            }
        }
        val handshake = runSocksHandshake(
            reply = byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0), fullFallbackIpv6 = false,
        ) { session ->
            session.fullWarpDnsSocketFactory()
                .createSocket(InetAddress.getByAddress(byteArrayOf(1, 1, 1, 1)), 443).close()
        }
        val token = ByteArray(32) { (it + 1).toByte() }
        assertArrayEquals(
            Base64.getUrlEncoder().withoutPadding().encode(token),
            handshake.authentication.copyOfRange(14, handshake.authentication.size),
        )
        assertArrayEquals(byteArrayOf(5, 1, 0, 1, 1, 1, 1, 1, 1, 0xBB.toByte()), handshake.connectRequest)
    }

    private fun runSocksHandshake(
        reply: ByteArray,
        expectConnectFailure: Boolean = false,
        fullFallbackIpv6: Boolean? = null,
        connect: (LinuxTelegramUnderlayRelay.Session) -> Unit,
    ): SocksHandshake {
        val token = ByteArray(32) { (it + 1).toByte() }
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SocksHandshake> {
            server.accept().use { socket ->
                socket.soTimeout = 2_000
                val input = DataInputStream(socket.getInputStream())
                val output = socket.getOutputStream()
                val greeting = input.readNBytes(3)
                output.write(byteArrayOf(5, 2))
                output.flush()

                val authenticationVersion = input.readUnsignedByte()
                val userNameLength = input.readUnsignedByte()
                val username = input.readNBytes(userNameLength)
                val passwordLength = input.readUnsignedByte()
                val password = input.readNBytes(passwordLength)
                val authentication = byteArrayOf(authenticationVersion.toByte(), userNameLength.toByte()) + username +
                    byteArrayOf(passwordLength.toByte()) + password
                output.write(byteArrayOf(1, 0))
                output.flush()

                val connectRequest = ByteArrayOutputStream().apply {
                    val header = input.readNBytes(4)
                    write(header)
                    when (header.getOrNull(3)?.toInt()?.and(0xff)) {
                        1 -> write(input.readNBytes(4))
                        4 -> write(input.readNBytes(16))
                        3 -> {
                            val nameLength = input.readUnsignedByte()
                            write(nameLength)
                            write(input.readNBytes(nameLength))
                        }
                        else -> Unit
                    }
                    write(input.readNBytes(2))
                }.toByteArray()
                output.write(reply)
                output.flush()
                if (!expectConnectFailure) assertEquals(-1, input.read())
                SocksHandshake(greeting, authentication, connectRequest)
            }
        }
        try {
            val session = LinuxTelegramUnderlayRelay.Session(
                lease = LinuxHelperSessionLease(
                    leaseId = "12345678-1234-4234-8234-123456789abc",
                    ready = LinuxHelperReady(ready = "READY", port = server.localPort, token = token),
                    exitSignal = CompletableFuture(),
                ) {},
                port = server.localPort,
                token = token,
                fullFallbackIpv6 = fullFallbackIpv6,
            )
            session.use { connect(it) }
            return future.get(3, TimeUnit.SECONDS)
        } finally {
            server.close()
            executor.shutdownNow()
        }
    }

    private fun newSession(
        port: Int,
        fullFallbackIpv6: Boolean? = null,
    ): LinuxTelegramUnderlayRelay.Session = LinuxTelegramUnderlayRelay.Session(
        lease = LinuxHelperSessionLease(
            leaseId = "12345678-1234-4234-8234-123456789abc",
            ready = LinuxHelperReady(ready = "READY", port = port, token = ByteArray(32)),
            exitSignal = CompletableFuture(),
        ) {},
        port = port,
        token = ByteArray(32),
        fullFallbackIpv6 = fullFallbackIpv6,
    )

    private data class SocksHandshake(
        val greeting: ByteArray,
        val authentication: ByteArray,
        val connectRequest: ByteArray,
    )
}
