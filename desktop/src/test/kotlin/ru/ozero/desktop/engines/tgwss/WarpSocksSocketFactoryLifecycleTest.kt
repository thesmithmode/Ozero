package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpSocksSocketFactoryLifecycleTest {
    @Test
    fun `hostname overload sends names to SOCKS without physical DNS`() {
        for ((host, type) in listOf("telegram.invalid" to DOMAIN, "192.0.2.8" to IPV4)) {
            SocksProxy(authMethod = USERNAME_PASSWORD).use { proxy ->
                val factory = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD)
                factory.createSocket(host, 443).use { socket ->
                    val request = proxy.request.get(2, TimeUnit.SECONDS)
                    assertEquals(type, request.addressType)
                    assertEquals(host, request.domain)
                    socket.getOutputStream().write(byteArrayOf(1, 2, 3, 4))
                    assertArrayEquals(byteArrayOf(1, 2, 3, 4), socket.getInputStream().readNBytes(4))
                }
            }
        }
    }

    @Test
    @Suppress("NestedBlockDepth")
    fun `authenticated socket encodes domain IPv4 and IPv6 destinations and relays data`() {
        val destinations = listOf(
            InetSocketAddress.createUnresolved("telegram.example", 443) to DOMAIN,
            InetSocketAddress(InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 8)), 443) to IPV4,
            InetSocketAddress(
                InetAddress.getByAddress(
                    byteArrayOf(0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1),
                ),
                443,
            ) to IPV6,
        )

        destinations.forEach { (destination, expectedType) ->
            SocksProxy(authMethod = USERNAME_PASSWORD).use { proxy ->
                val socket = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket()
                socket.soTimeout = 1_000
                socket.tcpNoDelay = true
                socket.keepAlive = true
                try {
                    socket.connect(destination, 2_000)
                    val request = proxy.request.get(2, TimeUnit.SECONDS)

                    assertEquals(expectedType, request.addressType)
                    assertEquals(443, request.port)
                    assertEquals(USERNAME, request.username)
                    assertEquals(PASSWORD, request.password)
                    assertTrue(socket.isConnected)
                    assertTrue(socket.isBound)
                    assertEquals(1_000, socket.soTimeout)
                    assertTrue(socket.tcpNoDelay)
                    assertTrue(socket.keepAlive)

                    assertConnectedOptions(socket, proxy.port)
                    if (expectedType == DOMAIN) assertEquals("telegram.example", request.domain)
                    val payload = byteArrayOf(1, 2, 3, 4)
                    socket.getOutputStream().write(payload)
                    socket.getOutputStream().flush()
                    assertArrayEquals(payload, socket.getInputStream().readNBytes(payload.size))
                    socket.close()
                    socket.close()
                    assertTrue(socket.isClosed)
                    assertThrows(IOException::class.java) { socket.connect(destination, 1_000) }
                } finally {
                    socket.close()
                }
            }
        }
    }

    @Test
    fun `authenticated socket rejects servers without the required method or credential acceptance`() {
        SocksProxy(authMethod = NO_AUTH).use { proxy ->
            val socket = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket()

            val failure = assertThrows(IOException::class.java) {
                socket.connect(InetSocketAddress.createUnresolved("telegram.example", 443), 2_000)
            }

            assertTrue(failure.message.orEmpty().contains("does not offer username/password"))
            socket.close()
        }

        SocksProxy(authMethod = USERNAME_PASSWORD, authStatus = 1).use { proxy ->
            val socket = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket()

            val failure = assertThrows(IOException::class.java) {
                socket.connect(InetSocketAddress.createUnresolved("telegram.example", 443), 2_000)
            }

            assertTrue(failure.message.orEmpty().contains("rejected per-session credentials"))
            val auth = proxy.auth.get(2, TimeUnit.SECONDS)
            assertEquals(USERNAME, auth.username)
            assertEquals(PASSWORD, auth.password)
            assertFalse(socket.isConnected)
            socket.close()
        }
    }

    @Test
    fun `authenticated socket surfaces a rejected destination status`() {
        SocksProxy(authMethod = USERNAME_PASSWORD, connectStatus = 2).use { proxy ->
            val socket = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket()

            val failure = assertThrows(ConnectException::class.java) {
                socket.connect(InetSocketAddress.createUnresolved("telegram.example", 443), 2_000)
            }

            assertTrue(failure.message.orEmpty().contains("status 2"))
            assertEquals(DOMAIN, proxy.request.get(2, TimeUnit.SECONDS).addressType)
            socket.close()
        }
    }

    @Test
    fun `factory rejects invalid session parameters and caller selected local bindings`() {
        listOf(0, 65536).forEach { port ->
            assertThrows(IllegalArgumentException::class.java) { WarpSocksSocketFactory(port, USERNAME, PASSWORD) }
        }
        listOf("", "a".repeat(256), "a b").forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) { WarpSocksSocketFactory(1, invalid, PASSWORD) }
            assertThrows(IllegalArgumentException::class.java) { WarpSocksSocketFactory(1, USERNAME, invalid) }
        }
        val factory = WarpSocksSocketFactory(65535, USERNAME, PASSWORD)
        val address = InetAddress.getLoopbackAddress()
        val wildcard = InetAddress.getByAddress(ByteArray(4))
        listOf(address to 0, wildcard to 1234).forEach { (local, port) ->
            assertThrows(IOException::class.java) { factory.createSocket(address, 443, local, port) }
            assertThrows(IOException::class.java) { factory.createSocket("127.0.0.1", 443, local, port) }
        }
    }

    @Test
    fun `unconnected socket defers options and refuses IO and invalid destinations`() {
        val socket = WarpSocksSocketFactory(1, USERNAME, PASSWORD).createSocket()
        socket.use {
            assertFalse(it.isClosed)
            assertFalse(it.isConnected)
            assertFalse(it.isBound)
            assertFalse(it.isInputShutdown)
            assertFalse(it.isOutputShutdown)
            assertNull(it.channel)
            assertNull(it.inetAddress)
            assertNull(it.remoteSocketAddress)
            assertNull(it.localSocketAddress)
            assertTrue(it.localAddress.isLoopbackAddress)
            assertEquals(-1, it.localPort)
            assertEquals(0, it.port)
            it.soTimeout = 500
            it.keepAlive = true
            it.tcpNoDelay = true
            assertThrows(IllegalArgumentException::class.java) { socket.soTimeout = -1 }
            assertEquals(500, it.soTimeout)
            assertTrue(it.keepAlive)
            assertTrue(it.tcpNoDelay)
            assertThrows(IOException::class.java) { socket.getInputStream() }
            assertThrows(IOException::class.java) { socket.getOutputStream() }
            assertThrows(IOException::class.java) { socket.shutdownInput() }
            assertThrows(IOException::class.java) { socket.shutdownOutput() }
            assertThrows(IOException::class.java) { socket.connect(null, 1000) }
            assertThrows(IOException::class.java) { socket.connect(InetSocketAddress(0), 1000) }
        }
        assertTrue(socket.isClosed)
        assertThrows(IOException::class.java) { socket.connect(InetSocketAddress(443), 1000) }
    }

    @Test
    fun `wildcard bindings consume variable length reply addresses before relaying payloads`() {
        val domain = byteArrayOf(3, 3, 97, 98, 99)
        val ipv6 = byteArrayOf(4) + ByteArray(16)
        val wildcard = InetAddress.getByAddress(ByteArray(4))
        for (address in listOf(domain, ipv6)) {
            val reply = byteArrayOf(5, 0, 0) + address + byteArrayOf(1, 2)
            SocksProxy(USERNAME_PASSWORD, reply = reply).use { proxy ->
                val factory = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD)
                val socket = if (address === domain) {
                    factory.createSocket("127.0.0.1", 443, wildcard, 0)
                } else {
                    factory.createSocket(InetAddress.getLoopbackAddress(), 443, wildcard, 0)
                }
                socket.use {
                    it.soTimeout = 2_000
                    val payload = byteArrayOf(4, 3, 2, 1)
                    it.getOutputStream().write(payload)
                    it.shutdownOutput()
                    assertTrue(it.isOutputShutdown)
                    assertArrayEquals(payload, it.getInputStream().readNBytes(4))
                    it.shutdownInput()
                    assertTrue(it.isInputShutdown)
                }
            }
        }
    }

    @Test
    fun `invalid versions reserved bytes and unknown reply types never publish a socket`() {
        val fixtures = listOf(
            SocksProxy(USERNAME_PASSWORD, methodVersion = 4) to "does not offer",
            SocksProxy(USERNAME_PASSWORD, authVersion = 2) to "rejected",
            SocksProxy(USERNAME_PASSWORD, reply = byteArrayOf(4, 0, 0, 1)) to "version",
            SocksProxy(USERNAME_PASSWORD, reply = byteArrayOf(5, 0, 1, 1)) to "RSV",
            SocksProxy(USERNAME_PASSWORD, reply = byteArrayOf(5, 0, 0, 7)) to "address type",
        )
        try {
            for ((proxy, message) in fixtures) {
                WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket().use { socket ->
                    val failure = assertThrows(IOException::class.java) {
                        socket.connect(InetSocketAddress.createUnresolved("test.example", 443), 2_000)
                    }
                    assertTrue(failure.message.orEmpty().contains(message))
                    assertFalse(socket.isConnected)
                }
            }
        } finally {
            fixtures.forEach { it.first.close() }
        }
    }

    @Test
    fun `invalid unresolved names fail after authentication without sending CONNECT`() {
        for (name in listOf("", "bad name", List(5) { "a".repeat(60) }.joinToString("."))) {
            SocksProxy(USERNAME_PASSWORD).use { proxy ->
                WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket().use { socket ->
                    assertThrows(UnknownHostException::class.java) {
                        socket.connect(InetSocketAddress.createUnresolved(name, 443), 2_000)
                    }
                    assertEquals(USERNAME, proxy.auth.get(2, TimeUnit.SECONDS).username)
                    assertFalse(socket.isConnected)
                }
            }
        }
    }

    @Test
    fun `closing while awaiting CONNECT reply prevents delegate publication`() {
        val replyAllowed = CompletableFuture<Unit>()
        SocksProxy(USERNAME_PASSWORD, replyAllowed = replyAllowed).use { proxy ->
            val socket = WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket()
            socket.use {
                val outcome = CompletableFuture.supplyAsync {
                    runCatching { socket.connect(InetSocketAddress.createUnresolved("test.example", 443), 2_000) }
                }
                try {
                    assertEquals(443, proxy.request.get(2, TimeUnit.SECONDS).port)
                    socket.close()
                    val failure = outcome.get(2, TimeUnit.SECONDS).exceptionOrNull()
                    assertEquals("WARP SOCKS socket closed during connect", failure?.message)
                    assertFalse(socket.isConnected)
                    assertTrue(socket.isClosed)
                } finally {
                    replyAllowed.complete(Unit)
                }
            }
        }
    }

    @Test
    fun `a delayed CONNECT reply cannot replace the winning delegate`() {
        val replyAllowed = CompletableFuture<Unit>()
        SocksProxy(USERNAME_PASSWORD, replyAllowed = replyAllowed).use { slow ->
            val socket = WarpSocksSocketFactory(slow.port, USERNAME, PASSWORD).createSocket()
            socket.use { assertWinningConnection(slow, socket, replyAllowed) }
        }
    }

    private fun assertWinningConnection(
        slow: SocksProxy,
        socket: java.net.Socket,
        replyAllowed: CompletableFuture<Unit>,
    ) {
        val destination = InetSocketAddress.createUnresolved("first.example", 443)
        val pending = CompletableFuture.supplyAsync { runCatching { socket.connect(destination, 2_000) } }
        try {
            assertEquals("first.example", slow.request.get(2, TimeUnit.SECONDS).domain)
            SocksProxy(USERNAME_PASSWORD, server = slow.server).use { winner ->
                socket.connect(InetSocketAddress.createUnresolved("winner.example", 443), 2_000)
                assertEquals("winner.example", winner.request.get(2, TimeUnit.SECONDS).domain)
                replyAllowed.complete(Unit)
                val failure = pending.get(2, TimeUnit.SECONDS).exceptionOrNull()
                assertEquals("WARP SOCKS socket closed during connect", failure?.message)
                socket.soTimeout = 2_000
                val payload = byteArrayOf(4, 3, 2, 1)
                socket.getOutputStream().write(payload)
                assertArrayEquals(payload, socket.getInputStream().readNBytes(4))
            }
        } finally {
            replyAllowed.complete(Unit)
        }
    }

    @Test
    fun `invalid timeout is wrapped and does not prevent a later valid connection`() {
        val destination = InetSocketAddress.createUnresolved("test.example", 443)
        SocksProxy(USERNAME_PASSWORD).use { proxy ->
            WarpSocksSocketFactory(proxy.port, USERNAME, PASSWORD).createSocket().use { socket ->
                val failure = assertThrows(IOException::class.java) { socket.connect(destination, -1) }
                assertTrue(failure.cause is IllegalArgumentException)
                assertFalse(socket.isConnected)
                socket.connect(destination, 2_000)
                assertEquals("test.example", proxy.request.get(2, TimeUnit.SECONDS).domain)
            }
        }
    }

    private fun assertConnectedOptions(socket: java.net.Socket, proxyPort: Int) {
        assertFalse(socket.isClosed)
        assertFalse(socket.isInputShutdown)
        assertFalse(socket.isOutputShutdown)
        assertEquals(proxyPort, socket.port)
        assertEquals(InetSocketAddress(socket.inetAddress, proxyPort), socket.remoteSocketAddress)
        assertEquals(InetSocketAddress(socket.localAddress, socket.localPort), socket.localSocketAddress)
        assertTrue(socket.inetAddress.isLoopbackAddress)
        assertNull(socket.channel)
        socket.soTimeout = 2_000
        socket.keepAlive = false
        socket.tcpNoDelay = false
        assertEquals(2_000, socket.soTimeout)
        assertFalse(socket.keepAlive)
        assertFalse(socket.tcpNoDelay)
    }

    private class SocksProxy(
        private val authMethod: Int,
        private val authStatus: Int = 0,
        private val connectStatus: Int = 0,
        private val methodVersion: Byte = 5,
        private val authVersion: Byte = 1,
        private val reply: ByteArray = byteArrayOf(5, connectStatus.toByte(), 0, IPV4.toByte(), 127, 0, 0, 1, 0, 0),
        private val replyAllowed: CompletableFuture<Unit>? = null,
        val server: ServerSocket = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))),
    ) : AutoCloseable {
        val port: Int = server.localPort
        val auth = CompletableFuture<Auth>()
        val request = CompletableFuture<RequestRecord>()
        private val worker = Thread(::serve).apply {
            isDaemon = true
            start()
        }

        private fun serve() {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 2_000
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    check(input.readUnsignedByte() == 5)
                    val methodCount = input.readUnsignedByte()
                    val methods = ByteArray(methodCount)
                    input.readFully(methods)
                    output.write(byteArrayOf(methodVersion, authMethod.toByte()))
                    output.flush()
                    if (authMethod != USERNAME_PASSWORD) return

                    check(input.readUnsignedByte() == 1)
                    val username = ByteArray(input.readUnsignedByte())
                    input.readFully(username)
                    val password = ByteArray(input.readUnsignedByte())
                    input.readFully(password)
                    auth.complete(Auth(username.toString(Charsets.US_ASCII), password.toString(Charsets.US_ASCII)))
                    output.write(byteArrayOf(authVersion, authStatus.toByte()))
                    output.flush()
                    if (authStatus != 0) return

                    check(input.readUnsignedByte() == 5)
                    check(input.readUnsignedByte() == 1)
                    check(input.readUnsignedByte() == 0)
                    val type = input.readUnsignedByte()
                    val domain = when (type) {
                        DOMAIN -> ByteArray(input.readUnsignedByte()).also { input.readFully(it) }
                            .toString(Charsets.US_ASCII)
                        IPV4 -> ByteArray(4).also { input.readFully(it) }
                            .joinToString(".") { it.toUByte().toString() }
                        IPV6 -> ByteArray(16).also { input.readFully(it) }
                            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
                        else -> error("Unexpected SOCKS address type $type")
                    }
                    val port = input.readUnsignedShort()
                    request.complete(
                        RequestRecord(
                            addressType = type,
                            domain = domain,
                            port = port,
                            username = username.toString(Charsets.US_ASCII),
                            password = password.toString(Charsets.US_ASCII),
                        ),
                    )
                    replyAllowed?.get(3, TimeUnit.SECONDS)
                    output.write(reply)
                    output.flush()
                    if (connectStatus == 0) {
                        val payload = ByteArray(4)
                        input.readFully(payload)
                        output.write(payload)
                        output.flush()
                    }
                }
            } catch (failure: Throwable) {
                auth.completeExceptionally(failure)
                request.completeExceptionally(failure)
            }
        }

        override fun close() {
            server.close()
            worker.join(1_000)
            check(!worker.isAlive) { "SOCKS proxy fixture did not stop" }
        }
    }

    private data class Auth(val username: String, val password: String)

    private data class RequestRecord(
        val addressType: Int,
        val domain: String,
        val port: Int,
        val username: String,
        val password: String,
    )

    private companion object {
        const val USERNAME = "tgwss-test-user"
        const val PASSWORD = "tgwss-test-password"
        const val NO_AUTH = 0
        const val USERNAME_PASSWORD = 2
        const val IPV4 = 1
        const val DOMAIN = 3
        const val IPV6 = 4
    }
}
