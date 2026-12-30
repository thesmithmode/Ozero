package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class WarpRoutedSocksAuthenticationTest {
    @Test
    fun `credential verifier buffers are wiped and holder drops immutable string references`() {
        val credentials = WarpRoutedSocksCredentials.create()
        val username = credentials.username
        val password = credentials.password
        val usernameBytes = username.toByteArray(Charsets.US_ASCII)
        val passwordBytes = password.toByteArray(Charsets.US_ASCII)

        assertFalse(credentials.matches(byteArrayOf(), passwordBytes))
        assertFalse(credentials.matches(usernameBytes, byteArrayOf()))
        assertTrue(credentials.matches(usernameBytes, passwordBytes))
        credentials.wipe()
        credentials.wipe()

        assertFalse(credentials.matches(usernameBytes, passwordBytes))
        assertEquals("", credentials.username)
        assertEquals("", credentials.password)
        val verifierFields = listOf("usernameBytes", "passwordBytes").map { name ->
            WarpRoutedSocksCredentials::class.java.getDeclaredField(name).apply { isAccessible = true }
        }
        verifierFields.forEach { field ->
            assertTrue((field.get(credentials) as ByteArray).all { it == 0.toByte() })
        }
        usernameBytes.fill(0)
        passwordBytes.fill(0)
    }

    @Test
    fun `BIND and malformed control requests fail closed`() {
        val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(byteArrayOf(5, 2, 0, 1, 127, 0, 0, 1, 0, 80))
                output.flush()
                val bindReply = ByteArray(10).also(input::readFully).map { it.toInt() and 0xff }
                assertEquals(listOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0), bindReply)
            }
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                handshake(input, output, endpoint)
                output.write(byteArrayOf(5, 1, 1, 1, 127, 0, 0, 1, 0, 80))
                output.flush()
                assertEquals(-1, input.read(), "A nonzero SOCKS RSV field must close the client")
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `SOCKS requires per-session credentials and refuses no-auth`() {
        val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
        val endpoint = server.start()
        try {
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 0))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(0xff, input.readUnsignedByte())
                assertEquals(-1, input.read())
            }
            Socket(endpoint.host, endpoint.port).use { client ->
                client.soTimeout = 2_000
                val input = DataInputStream(client.getInputStream())
                val output = client.getOutputStream()
                output.write(byteArrayOf(5, 1, 2))
                output.flush()
                assertEquals(5, input.readUnsignedByte())
                assertEquals(2, input.readUnsignedByte())
                val wrongUser = "wrong-user".toByteArray(Charsets.US_ASCII)
                val wrongPass = "wrong-password".toByteArray(Charsets.US_ASCII)
                output.write(
                    byteArrayOf(1, wrongUser.size.toByte()) + wrongUser +
                        byteArrayOf(wrongPass.size.toByte()) + wrongPass
                )
                output.flush()
                assertEquals(1, input.readUnsignedByte())
                assertEquals(1, input.readUnsignedByte())
                assertEquals(-1, input.read())
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `SOCKS closes clients with invalid authentication version or empty credential fields`() {
        val server = WarpRoutedSocksServer({ true }, destinationAllowed = { it.isLoopbackAddress })
        val endpoint = server.start()
        try {
            for (authentication in listOf(
                byteArrayOf(2, 1, 'u'.code.toByte(), 1, 'p'.code.toByte()),
                byteArrayOf(1, 0),
                byteArrayOf(1, 1, 'u'.code.toByte(), 0),
            )) {
                Socket(endpoint.host, endpoint.port).use { client ->
                    client.soTimeout = 2_000
                    val input = DataInputStream(client.getInputStream())
                    val output = client.getOutputStream()
                    output.write(byteArrayOf(5, 1, 2))
                    output.flush()
                    assertEquals(5, input.readUnsignedByte())
                    assertEquals(2, input.readUnsignedByte())
                    output.write(authentication)
                    output.flush()
                    assertEquals(-1, input.read(), "Malformed authentication fields must close the client")
                }
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun `endpoint is loopback-only and injects only its port`() {
        val endpoint = WarpRoutedSocksEndpoint("127.0.0.1", 43210, "user-123", "secret-456")
        val config = endpoint.applyToEngineConfig("{\"socksPort\":1080}")
        assertTrue(config.contains("\"warpSocksPort\":43210"))
        assertTrue(config.contains("\"warpSocksUsername\":\"user-123\""))
        assertTrue(config.contains("\"warpSocksPassword\":\"secret-456\""))
        assertTrue(config.contains("\"socksPort\":1080"))
        assertFalse(config.contains("0.0.0.0"))
    }
}
