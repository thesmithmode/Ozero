package ru.ozero.desktop.engines.fptn

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.util.Base64

class FptnDesktopTokenRedactionTest {
    @Test
    fun parsedTokenAndNestedToStringRedactCredentialsAndServerConfiguration() {
        val username = "FPTN_USERNAME_TEST_SENTINEL"
        val password = "FPTN_PASSWORD_TEST_SENTINEL"
        val serverHost = "FPTN_PRIVATE_HOST_TEST_SENTINEL.example"
        val fingerprint = "FPTN_FINGERPRINT_TEST_SENTINEL"
        val sourceJson = """
            {
              "version": 1,
              "username": "$username",
              "password": "$password",
              "servers": [{
                "name": "FPTN_SERVER_TEST_SENTINEL",
                "host": "$serverHost",
                "port": 443,
                "md5_fingerprint": "$fingerprint"
              }]
            }
        """.trimIndent()
        val rawToken = "fptn:" + Base64.getEncoder().encodeToString(sourceJson.toByteArray(StandardCharsets.UTF_8))

        val result = FptnDesktopTokenParser.parse(rawToken)
        assertTrue(result is FptnTokenParseResult.Parsed, "A valid FPTN token should parse")
        val parsed = result as FptnTokenParseResult.Parsed
        val renderings = listOf(
            result.toString(),
            parsed.token.toString(),
            parsed.token.servers.single().toString(),
        )

        renderings.forEach { rendered ->
            assertDoesNotContain(rendered, rawToken, sourceJson, username, password, serverHost, fingerprint)
        }
    }

    @Test
    fun invalidTokenResultDoesNotEchoTheInputToken() {
        val rawToken = "fptn:RAW_FPTN_TOKEN_TEST_SENTINEL_PRIVATE_KEY_LICENSE"

        val result = FptnDesktopTokenParser.parse(rawToken)

        assertTrue(result is FptnTokenParseResult.InvalidToken, "Malformed FPTN input should be rejected")
        assertDoesNotContain(result.toString(), rawToken, "RAW_FPTN_TOKEN_TEST_SENTINEL")
    }

    private fun assertDoesNotContain(rendered: String, vararg sensitiveValues: String) {
        sensitiveValues.forEach { value ->
            assertFalse(rendered.contains(value), "Redacted rendering must not contain sensitive input")
        }
    }
}
