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

    private fun token(json: String): String =
        "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))

    private companion object {
        const val MAX_ENCODED_CHARS = 2 * 1024 * 1024
        const val MAX_DECOMPRESSED_BYTES = 1024 * 1024
        const val VALID_COMPRESSED_JSON =
            "G3gAYIzTFfcjBLtJHiFzOsTZUr+QtWYm/KvPmPTNMqPTRyfHAQZmve0YJgdPgkCgFDgw6dmkOrMhvazPTnTkEgt4wYr5GtIPluORAEATwTEEGF7Zr4gbnHiTHdfd5S2MpDY="
    }
}
