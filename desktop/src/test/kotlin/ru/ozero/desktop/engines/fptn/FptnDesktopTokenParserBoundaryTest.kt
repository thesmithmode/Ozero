package ru.ozero.desktop.engines.fptn

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FptnDesktopTokenParserBoundaryTest {
    @Test
    fun `parses regular and censored server lists with normalized optional country codes`() {
        val json = """
            {
              "version": 4,
              "username": "test-user",
              "password": "test-password",
              "servers": [
                {"name":"Primary","host":"primary.example","port":443,"country_code":" us ","md5_fingerprint":"fingerprint"},
                {"name":"Fallback","host":"fallback.example","port":8443,"country_code":null,"countryCode":" gb "},
                {"name":"Invalid code","host":"invalid.example","port":443,"country_code":"usa","countryCode":"ca"},
                {"name":"Unspecified","host":"unspecified.example","port":443}
              ],
              "censored_zone_servers": [
                {"name":"Primary","host":"primary.example","port":443,"country_code":" us ","md5_fingerprint":"fingerprint"},
                {"name":"Censored","host":"censored.example","port":9443}
              ]
            }
        """.trimIndent()

        val result = FptnDesktopTokenParser.parse(token(json))

        assertTrue(result is FptnTokenParseResult.Parsed)
        val parsed = (result as FptnTokenParseResult.Parsed).token
        assertEquals(4, parsed.version)
        assertEquals("test-user", parsed.username)
        assertEquals("test-password", parsed.password)
        assertEquals(
            listOf(
                FptnDesktopServer("Primary", "primary.example", 443, "fingerprint", "US"),
                FptnDesktopServer("Fallback", "fallback.example", 8443, "", "GB"),
                FptnDesktopServer("Invalid code", "invalid.example", 443, "", null),
                FptnDesktopServer("Unspecified", "unspecified.example", 443, "", null),
                FptnDesktopServer("Censored", "censored.example", 9443, "", null),
            ),
            parsed.servers,
        )
    }

    @Test
    fun `accepts compressed token and rejects oversized decoded payload`() {
        val compressedControl = FptnDesktopTokenParser.parse("fptnb:$VALID_COMPRESSED_JSON")
        assertTrue(compressedControl is FptnTokenParseResult.Parsed)
        assertEquals("u", (compressedControl as FptnTokenParseResult.Parsed).token.username)

        val oversizedUncompressed = Base64.getEncoder().encodeToString(ByteArray(MAX_DECOMPRESSED_BYTES + 1))
        assertEquals(
            FptnTokenParseResult.InvalidToken,
            FptnDesktopTokenParser.parse("fptn:$oversizedUncompressed"),
        )

        val oversizedToken = "fptn:" + "A".repeat(MAX_ENCODED_CHARS)
        assertEquals(FptnTokenParseResult.InvalidToken, FptnDesktopTokenParser.parse(oversizedToken))
    }

    @Test
    fun `unsupported schemes return without decoding or logging`() {
        val validJson = """
            {"username":"u","password":"p","servers":[{"name":"Main","host":"server.example","port":443}]}
        """.trimIndent()
        val validToken = token(validJson)
        assertTrue(FptnDesktopTokenParser.parse(validToken) is FptnTokenParseResult.Parsed)

        assertEquals(
            FptnTokenParseResult.UnsupportedScheme,
            FptnDesktopTokenParser.parse("https://example.test/token"),
        )
    }

    @Test
    fun `compressed tokens enforce the same inclusive one mebibyte bound after expansion`() {
        // Brotli-compressed valid token JSON padded with spaces to 1048576 and 1048577 bytes.
        val exact =
            "W///D8h5YDvauegIwrsMjYpDaVuEZmtvornBJYtOV/bNgEBNLj1Q63/LW14mGrQORfbmnPzyMZjjmNHSASuu75XeXYs8XvDB4q/dP9RWAA=="
        val over =
            "mwAAEICcB7ajnYuOILzL0Kg4lLZFaLb2JpobXLLodGXfDAjU5NIDtf63vOVlokHrUGRvzskvH4M5jhktHbDi+l7p3bXI4wUfLD7b/UNtBQ=="
        assertTrue(FptnDesktopTokenParser.parse("fptnb:$exact") is FptnTokenParseResult.Parsed)
        assertEquals(FptnTokenParseResult.InvalidToken, FptnDesktopTokenParser.parse("fptnb:$over"))
    }

    @Test
    fun `empty ordinary and censored server lists cannot form a usable token`() {
        val json = """{"username":"u","password":"p","servers":[],"censored_zone_servers":[]}"""
        assertEquals(FptnTokenParseResult.InvalidToken, FptnDesktopTokenParser.parse(token(json)))
    }

    @Test
    fun `server port cannot be truncated or wrapped into a different endpoint`() {
        fun parse(port: String): FptnTokenParseResult {
            val json = """{"username":"u","password":"p","servers":[{"name":"n","host":"h","port":$port}]}"""
            return FptnDesktopTokenParser.parse(token(json))
        }
        for (port in listOf("1", "65535", "443.0", "\"443\"")) {
            assertTrue(parse(port) is FptnTokenParseResult.Parsed)
        }
        for (port in listOf("443.1", "4294967739", "0", "65536", "false", "null", "\"-1\"")) {
            assertEquals(FptnTokenParseResult.InvalidToken, parse(port), port)
        }
    }

    private fun token(json: String): String =
        "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

    private companion object {
        const val MAX_ENCODED_CHARS = 2 * 1024 * 1024
        const val MAX_DECOMPRESSED_BYTES = 1024 * 1024
        const val VALID_COMPRESSED_JSON =
            "G3gAYIzTFfcjBLtJHiFzOsTZUr+QtWYm/KvPmPTNMqPTRyfHAQZmve0YJgdPgkCgFDgw6dmkOrMhvazPTnTkEgt4wYr5GtIPluORAEATwTEEGF7Zr4gbnHiTHdfd5S2MpDY="
    }
}
