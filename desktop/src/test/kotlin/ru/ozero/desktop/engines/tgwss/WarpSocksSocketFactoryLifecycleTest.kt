package ru.ozero.desktop.engines.tgwss

import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpSocksSocketFactoryLifecycleTest {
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

    private class SocksProxy(
        private val authMethod: Int,
        private val authStatus: Int = 0,
        private val connectStatus: Int = 0,
    ) : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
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
                    output.write(byteArrayOf(5, authMethod.toByte()))
                    output.flush()
                    if (authMethod != USERNAME_PASSWORD) return

                    check(input.readUnsignedByte() == 1)
                    val username = ByteArray(input.readUnsignedByte())
                    input.readFully(username)
                    val password = ByteArray(input.readUnsignedByte())
                    input.readFully(password)
                    auth.complete(Auth(username.toString(Charsets.US_ASCII), password.toString(Charsets.US_ASCII)))
                    output.write(byteArrayOf(1, authStatus.toByte()))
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
                    output.write(byteArrayOf(5, connectStatus.toByte(), 0, IPV4.toByte(), 127, 0, 0, 1, 0, 0))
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
