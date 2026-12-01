package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksServerTest {
    @Test
    fun `credential verifier buffers are wiped and holder drops immutable string references`() {
        val credentials = WarpRoutedSocksCredentials.create()
        val username = credentials.username
        val password = credentials.password
        val usernameBytes = username.toByteArray(Charsets.US_ASCII)
        val passwordBytes = password.toByteArray(Charsets.US_ASCII)

        assertTrue(credentials.matches(usernameBytes, passwordBytes))
        credentials.wipe()
        credentials.wipe()

        assertFalse(credentials.matches(usernameBytes, passwordBytes))
        assertEquals("", credentials.username)
        assertEquals("", credentials.password)
        listOf("usernameBytes", "passwordBytes").forEach { name ->
            val field = WarpRoutedSocksCredentials::class.java.getDeclaredField(name).apply { isAccessible = true }
            assertTrue((field.get(credentials) as ByteArray).all { it == 0.toByte() })
        }
        usernameBytes.fill(0)
        passwordBytes.fill(0)
    }

    @Test
    fun `startup fails closed without a platform managed connector`() {
        val server = WarpRoutedSocksServer({ true })

        assertFalse(runCatching { server.start() }.isSuccess)
        assertTrue(server.isClosed())
    }

    @Test
    fun `non Telegram destinations and domains never reach connector`() {
        val attempts = AtomicInteger()
        val connector = WarpTargetSocketConnector { target, _ ->
            attempts.incrementAndGet()
            throw AssertionError("Unexpected outbound target: $target")
        }
        val server = WarpRoutedSocksServer({ true }, connector)
        val endpoint = server.start()
        try {
            assertEquals(SOCKS_ADDRESS_UNSUPPORTED, connect(endpoint, "1.1.1.1", 443))
            assertEquals(SOCKS_ADDRESS_UNSUPPORTED, connect(endpoint, "telegram.example", 443))
            assertEquals(0, attempts.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun `UDP and non WSS ports are rejected before connector`() {
        val attempts = AtomicInteger()
        val connector = WarpTargetSocketConnector { _, _ ->
            attempts.incrementAndGet()
            throw AssertionError("Unsupported request reached the connector")
        }
        val server = WarpRoutedSocksServer({ true }, connector)
        val endpoint = server.start()
        try {
            assertEquals(SOCKS_COMMAND_UNSUPPORTED, connect(endpoint, "149.154.175.50", 443, command = 3))
            assertEquals(SOCKS_ADDRESS_UNSUPPORTED, connect(endpoint, "149.154.175.50", 5222))
            assertEquals(0, attempts.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun `allowlisted Telegram target is handed to platform connector as numeric IPv4 TCP 443`() {
        ServerSocket(0, 1, LOOPBACK).use { localUpstream ->
            var connectedTarget: InetSocketAddress? = null
            val connector = WarpTargetSocketConnector { target, timeout ->
                connectedTarget = target
                assertEquals(10_000, timeout)
                val socket = Socket(LOOPBACK, localUpstream.localPort)
                WarpTargetSocketConnection(target, socket)
            }
            val server = WarpRoutedSocksServer({ true }, connector)
            val endpoint = server.start()
            try {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    authenticate(input, output, endpoint)
                    output.write(byteArrayOf(5, 1, 0, 1, 149.toByte(), 154.toByte(), 175.toByte(), 50, 1, 187.toByte()))
                    output.flush()
                    assertEquals(SOCKS_OK, readReply(input))
                    assertEquals(InetSocketAddress(InetAddress.getByName("149.154.175.50"), 443), connectedTarget)
                    localUpstream.accept().use { }
                }
            } finally {
                server.close()
            }
        }
    }

    private fun connect(endpoint: WarpRoutedSocksEndpoint, host: String, port: Int, command: Int = 1): Int {
        Socket(endpoint.host, endpoint.port).use { client ->
            client.soTimeout = 2_000
            val input = DataInputStream(client.getInputStream())
            val output = client.getOutputStream()
            authenticate(input, output, endpoint)
            if (host.all { it.isDigit() || it == '.' }) {
                val ip = host.split('.').map { it.toInt().toByte() }
                require(ip.size == 4)
                output.write(byteArrayOf(5, command.toByte(), 0, 1) + ip.toByteArray())
            } else {
                val bytes = host.toByteArray(Charsets.US_ASCII)
                output.write(byteArrayOf(5, command.toByte(), 0, 3, bytes.size.toByte()) + bytes)
            }
            output.write(byteArrayOf((port shr 8).toByte(), port.toByte()))
            output.flush()
            return readReply(input)
        }
    }

    private fun authenticate(input: DataInputStream, output: java.io.OutputStream, endpoint: WarpRoutedSocksEndpoint) {
        output.write(byteArrayOf(5, 1, 2))
        output.flush()
        assertEquals(5, input.readUnsignedByte())
        assertEquals(2, input.readUnsignedByte())
        val username = endpoint.username.toByteArray(Charsets.US_ASCII)
        val password = endpoint.password.toByteArray(Charsets.US_ASCII)
        try {
            output.write(byteArrayOf(1, username.size.toByte()) + username + byteArrayOf(password.size.toByte()) + password)
            output.flush()
            assertEquals(1, input.readUnsignedByte())
            assertEquals(0, input.readUnsignedByte())
        } finally {
            username.fill(0)
            password.fill(0)
        }
    }

    private fun readReply(input: DataInputStream): Int {
        assertEquals(5, input.readUnsignedByte())
        val status = input.readUnsignedByte()
        input.readFully(ByteArray(8))
        return status
    }

    companion object {
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val SOCKS_OK = 0
        private const val SOCKS_COMMAND_UNSUPPORTED = 7
        private const val SOCKS_ADDRESS_UNSUPPORTED = 8
    }
}
