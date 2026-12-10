package ru.ozero.singboxsubscription.parser

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class RawShareLinksParserJsonDefaultsMatrixTest {
    @Test
    fun `disabled TLS and disabled Reality leave default TLS values untouched`() {
        val disabled = JSONObject()
            .put("type", "vless")
            .put("server", "plain.example.com")
            .put("server_port", 443)
            .put("uuid", "vless-id")
            .put("tls", JSONObject().put("enabled", false).put("server_name", "ignored.example.com"))
        val realityDisabled = JSONObject()
            .put("type", "vmess")
            .put("server", "tls.example.com")
            .put("server_port", 8443)
            .put("uuid", "vmess-id")
            .put("multiplex", JSONObject().put("enabled", false))
            .put(
                "tls",
                JSONObject()
                    .put("enabled", true)
                    .put("server_name", "tls.example.com")
                    .put("alpn", JSONArray().put("").put("h2").put(7))
                    .put("utls", JSONObject().put("fingerprint", "firefox"))
                    .put("reality", JSONObject().put("enabled", false).put("public_key", "must-not-be-read")),
            )

        val result = parseOutbounds(disabled, realityDisabled)
        val vless = result[0] as VLESSBean
        val vmess = result[1] as VMessBean

        assertEquals("none", vless.security)
        assertEquals("", vless.sni)
        assertEquals("tls", vmess.security)
        assertEquals("tls.example.com", vmess.sni)
        assertEquals("h2,7", vmess.alpn)
        assertEquals("firefox", vmess.utlsFingerprint)
        assertEquals("", vmess.realityPublicKey)
        assertFalse(vmess.mux)
    }

    @Test
    fun `transport type defaults from network and headers override transport host`() {
        val vless = JSONObject()
            .put("type", "vless")
            .put("server", "proxy.example.com")
            .put("server_port", 443)
            .put("uuid", "vless-id")
            .put("network", "websocket")
            .put(
                "transport",
                JSONObject()
                    .put("host", JSONArray().put("one.example.com").put("two.example.com"))
                    .put("headers", JSONObject().put("host", "header.example.com"))
                    .put("path", "/ws")
                    .put("max_early_data", 64)
                    .put("early_data_header_name", "Sec-WebSocket-Protocol"),
            )
            .put("multiplex", JSONObject().put("enabled", true))
            .put("packet_encoding", "XUDP")

        val parsed = parseOutbounds(vless).single() as VLESSBean

        assertEquals("ws", parsed.type)
        assertEquals("header.example.com", parsed.host)
        assertEquals("/ws", parsed.path)
        assertEquals(64, parsed.maxEarlyData)
        assertEquals("Sec-WebSocket-Protocol", parsed.earlyDataHeaderName)
        assertEquals("xudp", parsed.packetEncoding)
        assertEquals(true, parsed.mux)
    }

    private fun parseOutbounds(vararg outbounds: JSONObject) = RawShareLinksParser.parse(
        JSONObject().put("outbounds", JSONArray().apply { outbounds.forEach { put(it) } }).toString(),
    )
}
