package ru.ozero.desktop.engines.fptn

import java.nio.charset.StandardCharsets
import java.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class FptnDesktopTokenParserCountryCodeMatrixTest {
    @Test
    fun `only trimmed two character ASCII country codes are normalized`() {
        val cases = listOf(
            "us" to "US",
            " GB " to "GB",
            "zz" to "ZZ",
            "a" to null,
            "usa" to null,
            "u1" to null,
            "u s" to null,
            "éu" to null,
            "u\ns" to null,
            "--" to null,
        )

        cases.forEach { (value, expected) ->
            val parsed = parseServer(JSONObject().put("country_code", value))
            assertEquals(expected, parsed.countryCode, "country code '$value'")
        }
    }

    @Test
    fun `legacy country alias is used when primary field is absent null or blank`() {
        listOf(
            JSONObject().put("countryCode", "ca"),
            JSONObject().put("country_code", JSONObject.NULL).put("countryCode", "ca"),
            JSONObject().put("country_code", "  ").put("countryCode", "ca"),
        ).forEach { fields ->
            assertEquals("CA", parseServer(fields).countryCode)
        }
    }

    @Test
    fun `malformed primary country code does not silently select the legacy alias`() {
        val server = JSONObject()
            .put("country_code", "USA")
            .put("countryCode", "ca")

        assertNull(parseServer(server).countryCode)
    }

    @Test
    fun `server identity retains distinct metadata while removing exact duplicates across lists`() {
        val identical = server("Primary", "vpn.example", 443, "fp", "us")
        val differentFingerprint = server("Primary", "vpn.example", 443, "other", "us")
        val differentCountry = server("Primary", "vpn.example", 443, "fp", "ca")
        val payload = JSONObject()
            .put("username", "user")
            .put("password", "pass")
            .put("servers", JSONArray().put(identical).put(differentFingerprint))
            .put("censored_zone_servers", JSONArray().put(identical).put(differentCountry))

        val result = FptnDesktopTokenParser.parse(token(payload.toString())) as FptnTokenParseResult.Parsed

        assertEquals(
            listOf(
                FptnDesktopServer("Primary", "vpn.example", 443, "fp", "US"),
                FptnDesktopServer("Primary", "vpn.example", 443, "other", "US"),
                FptnDesktopServer("Primary", "vpn.example", 443, "fp", "CA"),
            ),
            result.token.servers,
        )
    }

    private fun parseServer(fields: JSONObject): FptnDesktopServer {
        val payload = JSONObject()
            .put("username", "user")
            .put("password", "pass")
            .put(
                "servers",
                JSONArray().put(
                    server("Test", "vpn.example", 443, "", null).apply {
                        fields.keys().forEach { key -> put(key, fields.get(key)) }
                    }
                )
            )
        val result = FptnDesktopTokenParser.parse(token(payload.toString())) as FptnTokenParseResult.Parsed
        return result.token.servers.single()
    }

    private fun server(name: String, host: String, port: Int, fingerprint: String, countryCode: String?) =
        JSONObject()
            .put("name", name)
            .put("host", host)
            .put("port", port)
            .put("md5_fingerprint", fingerprint)
            .also { if (countryCode != null) it.put("country_code", countryCode) }

    private fun token(json: String): String =
        "fptn:" + Base64.getEncoder().encodeToString(json.toByteArray(StandardCharsets.UTF_8))
}
