package ru.ozero.desktop.engines.warp

import org.json.JSONException
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WarpRoutedSocksEndpointBoundaryMatrixTest {
    @Test
    fun `endpoint accepts inclusive port and credential length boundaries`() {
        listOf(1, 65_535).forEach { port ->
            listOf(1, 255).forEach { length ->
                val endpoint = WarpRoutedSocksEndpoint(
                    host = "127.0.0.1",
                    port = port,
                    username = "u".repeat(length),
                    password = "p".repeat(length),
                )
                assertEquals(port, endpoint.port)
                assertEquals(length, endpoint.username.length)
                assertEquals(length, endpoint.password.length)
            }
        }
    }

    @Test
    fun `endpoint rejects every non literal loopback host and out of range port`() {
        listOf("localhost", "127.0.0.2", "0.0.0.0", "::1", "127.0.0.1 ", "").forEach { host ->
            assertThrows(IllegalArgumentException::class.java) { endpoint(host = host) }
        }
        listOf(-1, 0, 65_536).forEach { port ->
            assertThrows(IllegalArgumentException::class.java) { endpoint(port = port) }
        }
    }

    @Test
    fun `endpoint rejects blank and oversized credentials independently`() {
        listOf("", " ", "\t\n").forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { endpoint(username = value) }
            assertThrows(IllegalArgumentException::class.java) { endpoint(password = value) }
        }
        assertThrows(IllegalArgumentException::class.java) { endpoint(username = "u".repeat(256)) }
        assertThrows(IllegalArgumentException::class.java) { endpoint(password = "p".repeat(256)) }
    }

    @Test
    fun endpointToStringRedactsCredentials() {
        val endpoint = endpoint(username = "private-user", password = "private-password")

        assertEquals("WarpRoutedSocksEndpoint(<redacted>)", endpoint.toString())
    }

    @Test
    fun `config injection preserves unrelated fields and overwrites prior WARP endpoint values`() {
        val endpoint = endpoint(port = 43210, username = "user\"\\name", password = "secret\nvalue")
        val original = JSONObject(
            """
            {
              "socksPort": 1080,
              "warpSocksPort": 1,
              "warpSocksUsername": "stale-user",
              "warpSocksPassword": "stale-password",
              "dns": ["1.1.1.1"]
            }
            """.trimIndent(),
        )

        val config = JSONObject(endpoint.applyToTelegramEngineConfig(original.toString()))

        assertEquals(1080, config.getInt("socksPort"))
        assertEquals(43210, config.getInt("warpSocksPort"))
        assertEquals("user\"\\name", config.getString("warpSocksUsername"))
        assertEquals("secret\nvalue", config.getString("warpSocksPassword"))
        assertEquals(
            listOf("1.1.1.1"),
            config.getJSONArray("dns").let { array ->
                (0 until array.length()).map(array::getString)
            }
        )
    }

    @Test
    fun `config injection rejects malformed JSON without returning a partial config`() {
        val endpoint = endpoint()
        listOf("", "not-json", "{broken", "[]").forEach { input ->
            assertThrows(JSONException::class.java) { endpoint.applyToTelegramEngineConfig(input) }
        }
    }

    private fun endpoint(
        host: String = "127.0.0.1",
        port: Int = 1080,
        username: String = "user",
        password: String = "password",
    ) = WarpRoutedSocksEndpoint(host, port, username, password)
}
