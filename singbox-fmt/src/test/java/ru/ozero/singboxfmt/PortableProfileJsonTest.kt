package ru.ozero.singboxfmt

import org.json.JSONObject
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class PortableProfileJsonTest {
    @Test
    fun `four fixed profile types round trip without exposing binary object deserialization to files`() {
        val profiles = listOf(
            VLESSBean().apply {
                uuid = "fixture"
                flow = "fixture-flow"
                muxConcurrency = 3
                name = "東"
            },
            VMessBean().apply {
                alterId = 2
                hy2DownMbps = 4_000_000_000L
                grpcMultiMode = true
            },
            TrojanBean().apply {
                password = "fixture"
                sni = "example.invalid"
            },
            ShadowsocksBean().apply {
                password = "fixture"
                pluginOpts = "fixture=1"
                serverPort = 65535
            },
        )
        for (profile in profiles) {
            val exported = PortableProfileJson.encode(profile)
            val restored = PortableProfileJson.decode(JSONObject(exported.toString()))
            assertEquals(profile.javaClass, restored.javaClass)
            assertEquals(exported.toString(), PortableProfileJson.encode(restored).toString())
        }
    }

    @Test
    fun `bad types or unknown fields cannot silently substitute another profile`() {
        fun invalid(kind: String, key: String, value: Any) {
            val bad = JSONObject().put("kind", kind).put("values", JSONObject().put(key, value))
            assertFailsWith<IllegalArgumentException> { PortableProfileJson.decode(bad) }
        }
        invalid("other", "port", 4)
        invalid("trojan", "unknown", true)
        invalid("trojan", "serverPort", 65536)
        invalid("vmess", "alterId", 1.5)
        invalid("vless", "mux", "false")
        invalid("shadowsocks", "password", 10)
        invalid("vmess", "alterId", Long.MAX_VALUE)
        assertTrue(PortableProfileJson.decode(PortableProfileJson.encode(TrojanBean())) is TrojanBean)
    }

    @Test
    fun `unsupported profile types and invalid endpoints cannot produce a restorable profile`() {
        assertFailsWith<IllegalArgumentException> { PortableProfileJson.encode(object : AbstractBean() {}) }
        val invalid = listOf("fixture.invalid" to 0, "fixture.invalid" to 65536, "  " to 443)
        for ((host, port) in invalid) {
            val local = TrojanBean().apply {
                serverAddress = host
                serverPort = port
            }
            assertFailsWith<IllegalArgumentException> { PortableProfileJson.encode(local) }
            val values = JSONObject().put("serverAddress", host).put("serverPort", port)
            val supplied = JSONObject().put("kind", "trojan").put("values", values)
            assertFailsWith<IllegalArgumentException> { PortableProfileJson.decode(supplied) }
        }

        for (port in listOf(1, 65535)) {
            val local = TrojanBean().apply {
                serverAddress = "::1"
                serverPort = port
            }
            val restored = PortableProfileJson.decode(PortableProfileJson.encode(local))
            assertEquals("::1", restored.serverAddress)
            assertEquals(port, restored.serverPort)
        }
    }
}
