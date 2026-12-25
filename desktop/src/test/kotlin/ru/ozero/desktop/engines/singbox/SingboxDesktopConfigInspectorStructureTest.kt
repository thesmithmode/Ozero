package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxDesktopConfigInspectorStructureTest {
    @Test
    fun `blank malformed and structurally incomplete configurations fail closed`() {
        listOf(
            "",
            "   ",
            "{broken",
            JSONObject().put("outbounds", validOutbounds()).toString(),
            JSONObject().put("inbounds", "not-an-array").put("outbounds", validOutbounds()).toString(),
            JSONObject()
                .put("inbounds", JSONArray().put("not-an-object"))
                .put("outbounds", validOutbounds())
                .toString(),
            JSONObject()
                .put("inbounds", JSONArray().put(JSONObject().put("type", "http")))
                .put("outbounds", validOutbounds())
                .toString(),
            JSONObject().put("inbounds", JSONArray().put(socks())).toString(),
            validConfig(inbounds = JSONArray().put(JSONObject().put("type", "socks")), outbounds = "not-an-array"),
            validConfig(outbounds = "not-an-array"),
            validConfig(outbounds = JSONArray().put("not-an-object")),
        ).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(invalid)
            }
        }
    }

    @Test
    fun `SOCKS inbound requires exactly one unauthenticated explicit loopback endpoint`() {
        val validOutbounds = validOutbounds()
        val invalidInbounds = listOf(
            JSONArray().put(socks().put("listen", JSONObject.NULL)),
            JSONArray().put(socks().put("listen", " 127.0.0.1")),
            JSONArray().put(socks().put("listen", 123)),
            JSONArray().put(socks().put("users", JSONArray())),
            JSONArray().put(socks().put("auth", "password")),
            JSONArray().put(socks().put("username", "user")),
            JSONArray().put(socks().put("password", "secret")),
            JSONArray().put(socks()).put(socks()),
        )

        invalidInbounds.forEach { inbounds ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(validConfig(inbounds, validOutbounds))
            }
        }
    }

    @Test
    fun `desktop profiles cannot create a second ingress or a control listener`() {
        val outbounds = validOutbounds()
        for (extra in listOf(
            JSONObject().put("type", "http").put("listen", "0.0.0.0").put("listen_port", 8080),
            JSONObject().put("type", "mixed").put("listen", "127.0.0.1").put("listen_port", 1081),
            JSONObject().put("type", "tun").put("auto_route", true),
        )) {
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopProfile.parse(validConfig(JSONArray().put(socks()).put(extra), outbounds))
            }
        }
        val controls = listOf(
            JSONObject().put("clash_api", JSONObject().put("external_controller", "0.0.0.0:9090")),
            JSONObject().put("clash_api", JSONObject().put("external_controller", "127.0.0.1:9090")),
            JSONObject().put("clash_api", JSONObject().put("external_ui", "external-ui")),
            JSONObject().put("clash_api", JSONObject().put("external_ui_download_url", "https://example.invalid/ui")),
            JSONObject().put("v2ray_api", JSONObject().put("listen", "127.0.0.1:8080")),
        )
        for (control in controls) {
            val source = JSONObject(validConfig()).put("experimental", control).toString()
            assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.parse(source) }
        }
        val safe = JSONObject(validConfig()).put(
            "experimental",
            JSONObject()
                .put("clash_api", JSONObject().put("external_controller", "").put("default_mode", "rule"))
                .put("v2ray_api", JSONObject().put("listen", ""))
                .put("cache_file", JSONObject().put("enabled", true)),
        ).toString()
        assertEquals(safe, SingboxDesktopProfile.parse(safe).sourceJson)
    }

    @Test
    fun `native case aliases cannot hide an independent ingress or control service`() {
        val external = JSONObject().put("external_controller", "0.0.0.0:9090")
        val cases = listOf(
            JSONObject(validConfig()).put("Experimental", JSONObject().put("clash_api", external)),
            JSONObject(validConfig()).put("experimental", JSONObject().put("CLASH_API", external)),
            JSONObject(validConfig()).put(
                "experimental",
                JSONObject().put("clash_api", JSONObject().put("EXTERNAL_CONTROLLER", "127.0.0.1:9090")),
            ),
            JSONObject(validConfig()).put(
                "experimental",
                JSONObject().put("v2ray_api", JSONObject().put("LISTEN", "127.0.0.1:8080")),
            ),
            JSONObject(validConfig()).put("Inbounds", JSONArray().put(socks().put("listen", "0.0.0.0"))),
            JSONObject(validConfig(inbounds = JSONArray().put(socks().put("LISTEN", "0.0.0.0")))),
            JSONObject(validConfig()).put("Outbounds", validOutbounds()),
            JSONObject(validConfig()).put(
                "outbounds",
                validOutbounds().put(JSONObject().put("type", "socks").put("SERVER", "other.example")),
            ),
        )
        for (config in cases) {
            assertThrows(IllegalArgumentException::class.java) { SingboxDesktopProfile.parse(config.toString()) }
        }
    }

    @Test
    fun `outbound types and server values are validated before use`() {
        val invalidOutbounds = listOf(
            JSONArray().put(JSONObject()),
            JSONArray().put(JSONObject().put("type", 5)),
            JSONArray().put(JSONObject().put("type", " ").put("server", "proxy.example")),
            JSONArray().put(JSONObject().put("type", "wireguard").put("server", 42)),
            JSONArray().put(JSONObject().put("type", "wireguard").put("server", "")),
            JSONArray().put(JSONObject().put("type", "wireguard").put("server", " proxy.example")),
            JSONArray().put(JSONObject().put("type", "wireguard").put("server", "192.0.2.999")),
            JSONArray().put(JSONObject().put("type", "wireguard").put("server", "proxy%tun0.example")),
            JSONArray().put(JSONObject().put("type", "wireguard").put("server", "-bad.example")),
        )

        invalidOutbounds.forEach { outbounds ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(validConfig(outbounds = outbounds))
            }
        }
    }

    @Test
    fun `fractional port cannot round to a valid integer listener`() {
        val config = validConfig().replace("1080", "1080.00000000000000000001")
        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(config)
        }
    }

    @Test
    fun `non finite port values and non loopback listeners are rejected`() {
        val nonFinitePort = """
            {"inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1e309}],
             "outbounds":[{"type":"shadowsocks","server":"proxy.example"}]}
        """.trimIndent()
        val nonLoopbackV4 = validConfig(inbounds = JSONArray().put(socks().put("listen", "128.0.0.1")))
        val nonLoopbackV6 = validConfig(inbounds = JSONArray().put(socks().put("listen", "2001:db8::1")))

        listOf(nonFinitePort, nonLoopbackV4, nonLoopbackV6).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(invalid)
            }
        }
    }

    @Test
    fun `nested containers contribute normalized unique endpoint hosts but ignored outbound types do not`() {
        val nested = JSONObject()
            .put("type", "trojan")
            .put(
                "options",
                JSONArray()
                    .put(JSONObject().put("type", "wireguard").put("server", "Proxy.Example."))
                    .put(JSONObject().put("type", "wireguard").put("server", "proxy.example"))
                    .put(JSONObject().put("type", "direct").put("server", "ignored.example")),
            )
        val outbounds = JSONArray()
            .put(JSONObject().put("type", "trojan").put("server", "192.0.2.7"))
            .put(nested)
            .put(JSONObject().put("type", "urltest").put("server", "also-ignored.example"))

        val inspection = SingboxDesktopConfigInspector.inspect(validConfig(outbounds = outbounds))

        assertEquals(listOf("192.0.2.7", "proxy.example"), inspection.upstreamHosts)
        assertEquals("127.0.0.1", inspection.socksHost)
        assertEquals(1080, inspection.socksPort)
    }

    @Test
    fun `endpoint objects contribute WireGuard peers but malformed entries fail closed`() {
        val root = JSONObject(validConfig())
        root.put(
            "endpoints",
            JSONArray().put(
                JSONObject().put("type", "wireguard").put(
                    "peers",
                    JSONArray().put(JSONObject().put("address", "Peer.Example."))
                        .put(JSONObject().put("address", "peer.example"))
                        .put(JSONObject().put("address", "")),
                ),
            ),
        )
        assertEquals(
            listOf("proxy.example", "peer.example"),
            SingboxDesktopConfigInspector.inspect(root.toString()).upstreamHosts,
        )
        root.put("endpoints", JSONArray().put("not-an-object"))
        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(root.toString())
        }
        assertEquals("sing-box endpoint entries must be objects", failure.message)
    }

    @Test
    fun `non endpoint types and resolver tags never become upstream hosts`() {
        val outbound = JSONObject().put("type", "socks")
            .put("server", "proxy.example")
            .put("domain_resolver", JSONObject().put("server", "dns-tag"))
            .put("nested", JSONObject().put("type", "DIRECT").put("server", "ignored.example"))
        val inspection = SingboxDesktopConfigInspector.inspect(validConfig(outbounds = JSONArray().put(outbound)))
        assertEquals(listOf("proxy.example"), inspection.upstreamHosts)
    }

    private fun validConfig(
        inbounds: JSONArray = JSONArray().put(socks()),
        outbounds: Any = validOutbounds(),
    ): String = JSONObject()
        .put("inbounds", inbounds)
        .put("outbounds", outbounds)
        .toString()

    private fun socks(): JSONObject = JSONObject()
        .put("type", "socks")
        .put("listen", "localhost")
        .put("listen_port", 1080)

    private fun validOutbounds(): JSONArray = JSONArray()
        .put(JSONObject().put("type", "shadowsocks").put("server", "proxy.example"))
}
