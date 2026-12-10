package ru.ozero.desktop.engines.fptn

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class FptnDesktopTokenParserFailureTest {
    @Test
    fun `invalid base64 json and compressed data are rejected`() {
        val malformedJson = encode("fptn:", "{not-json")
        val invalidBrotli = "fptnb:" + Base64.getEncoder().encodeToString("not-brotli".toByteArray())

        listOf("fptn:%%%", malformedJson, invalidBrotli).forEach { token ->
            assertEquals(FptnTokenParseResult.InvalidToken, FptnDesktopTokenParser.parse(token))
        }
    }

    @Test
    fun `payload shape and required credential failures return invalid token`() {
        val invalidPayloads = listOf(
            "{}",
            JSONObject().put("username", "user").put("password", "pass").put("servers", "not-an-array").toString(),
            JSONObject().put("username", "user").put("password", "pass").put("servers", "[]").toString(),
            JSONObject()
                .put("username", "user")
                .put("password", "pass")
                .put("servers", validServerArray())
                .put("censored_zone_servers", "not-an-array")
                .toString(),
            JSONObject()
                .put("password", "pass")
                .put("servers", validServerArray())
                .toString(),
            JSONObject()
                .put("username", "user")
                .put("servers", validServerArray())
                .toString(),
            JSONObject()
                .put("username", "user")
                .put("password", "pass")
                .put("servers", JSONArray().put(JSONObject.NULL))
                .toString(),
        )

        invalidPayloads.forEach { payload ->
            assertEquals(FptnTokenParseResult.InvalidToken, FptnDesktopTokenParser.parse(encode("fptn:", payload)))
        }
    }

    @Test
    fun `legacy payload defaults version and treats null censored servers as absent`() {
        val payload = JSONObject()
            .put("username", "legacy-user")
            .put("password", "legacy-password")
            .put(
                "servers",
                JSONArray().put(
                    JSONObject()
                        .put("name", "Main")
                        .put("host", "vpn.example")
                        .put("port", 443)
                        .put("country_code", " u1 "),
                ),
            )
            .put("censored_zone_servers", JSONObject.NULL)
            .toString()

        val result = FptnDesktopTokenParser.parse(encode("fptn:", payload))

        val token = (result as FptnTokenParseResult.Parsed).token
        assertEquals(1, token.version)
        assertEquals("legacy-user", token.username)
        assertEquals("legacy-password", token.password)
        assertEquals(listOf(FptnDesktopServer("Main", "vpn.example", 443, "", null)), token.servers)
    }

    @Test
    fun `whitespace in encoded content is ignored and invalid version falls back to one`() {
        val payload = JSONObject()
            .put("version", "unknown")
            .put("username", "user")
            .put("password", "pass")
            .put("servers", validServerArray())
            .toString()
        val encoded = Base64.getEncoder().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        val wrapped = encoded.chunked(20).joinToString(" \n")

        val result = FptnDesktopTokenParser.parse("fptn:$wrapped")

        assertEquals(1, (result as FptnTokenParseResult.Parsed).token.version)
    }

    private fun encode(prefix: String, payload: String): String =
        prefix + Base64.getEncoder().encodeToString(payload.toByteArray(StandardCharsets.UTF_8))

    private fun validServerArray(): JSONArray = JSONArray().put(
        JSONObject().put("name", "Main").put("host", "h").put("port", 443),
    )
}
