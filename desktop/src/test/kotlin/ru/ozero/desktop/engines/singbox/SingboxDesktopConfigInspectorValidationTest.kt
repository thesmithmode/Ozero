package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxDesktopConfigInspectorValidationTest {
    @Test
    fun `SOCKS listener accepts loopback aliases and canonicalizes IPv6 loopback`() {
        val cases = listOf(
            "localhost" to "127.0.0.1",
            "127.0.0.42" to "127.0.0.42",
            "::1" to "::1",
            "0:0:0:0:0:0:0:1" to "::1",
            "0000:0000:0000:0000:0000:0000:0000:0001" to "::1",
            "::0.0.0.1" to "::1",
        )

        cases.forEach { (listen, expectedHost) ->
            val inspection = SingboxDesktopConfigInspector.inspect(config(listen = listen))

            assertEquals(expectedHost, inspection.socksHost)
            assertEquals(1080, inspection.socksPort)
        }
    }

    @Test
    fun `SOCKS listener rejects IPv6 addresses adjacent to loopback`() {
        listOf("::", "::2", "::ffff:127.0.0.1").forEach { listen ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(config(listen = listen))
            }
        }
    }

    @Test
    fun `upstream server extraction normalizes IDN and nested IPv4 and IPv6 literals`() {
        val outbound = JSONObject()
            .put("type", "shadowsocks")
            .put("server", "BÜCHER.example.")
            .put(
                "transport",
                JSONObject().put(
                    "nested",
                    JSONArray()
                        .put(JSONObject().put("server", "2001:0db8::1"))
                        .put(JSONObject().put("server", "::ffff:192.0.2.1"))
                        .put(JSONObject().put("server", "192.0.2.8")),
                ),
            )
        val ignoredDirect = JSONObject().put("type", "direct").put("server", "ignored.example")

        val inspection = SingboxDesktopConfigInspector.inspect(
            config(outbounds = JSONArray().put(outbound).put(ignoredDirect)),
        )

        assertEquals(
            setOf(
                "xn--bcher-kva.example",
                "2001:db8:0:0:0:0:0:1",
                "0:0:0:0:0:ffff:c000:201",
                "192.0.2.8",
            ),
            inspection.upstreamHosts.toSet(),
        )
    }

    @Test
    fun `invalid SOCKS listeners ports authentication and ambiguous inbound are rejected`() {
        val validOutbounds = outbounds()
        val invalidConfigurations = listOf(
            config(listen = "0.0.0.0", outbounds = validOutbounds),
            config(listen = "127.000.0.1", outbounds = validOutbounds),
            config(listen = "::2", outbounds = validOutbounds),
            config(port = "1080", outbounds = validOutbounds),
            config(port = 0, outbounds = validOutbounds),
            config(port = 65_536, outbounds = validOutbounds),
            config(port = 1080.5, outbounds = validOutbounds),
            config(
                inbound = JSONObject()
                    .put("type", "socks")
                    .put("listen", "127.0.0.1")
                    .put("listen_port", 1080)
                    .put("users", JSONArray()),
                outbounds = validOutbounds,
            ),
            config(
                inbounds = JSONArray()
                    .put(socksInbound())
                    .put(socksInbound()),
                outbounds = validOutbounds,
            ),
        )

        invalidConfigurations.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(invalid)
            }
        }
    }

    @Test
    fun `invalid numeric host and malformed IPv6 endpoint are rejected`() {
        val invalidHosts = listOf(
            "999.1.1.1",
            "2001:::1",
            "2001::db8::1",
            "2001:db8::192.0.2.1:5",
            "proxy%eth0.example",
            "bad!hostname",
        )

        invalidHosts.forEach { host ->
            val invalidOutbound = JSONArray().put(JSONObject().put("type", "shadowsocks").put("server", host))

            assertThrows(IllegalArgumentException::class.java) {
                SingboxDesktopConfigInspector.inspect(config(outbounds = invalidOutbound))
            }
        }
    }

    @Test
    fun `non endpoint outbound types cannot satisfy explicit upstream requirement`() {
        val nonEndpoint = JSONArray()
            .put(JSONObject().put("type", "direct").put("server", "ignored.example"))
            .put(JSONObject().put("type", "block"))

        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(config(outbounds = nonEndpoint))
        }
    }

    private fun config(
        listen: String = "127.0.0.1",
        port: Any = 1080,
        outbounds: JSONArray = outbounds(),
        inbound: JSONObject = socksInbound(listen, port),
        inbounds: JSONArray = JSONArray().put(inbound),
    ): String = JSONObject()
        .put("inbounds", inbounds)
        .put("outbounds", outbounds)
        .toString()

    private fun socksInbound(listen: String = "127.0.0.1", port: Any = 1080): JSONObject = JSONObject()
        .put("type", "socks")
        .put("listen", listen)
        .put("listen_port", port)

    private fun outbounds(): JSONArray = JSONArray()
        .put(JSONObject().put("type", "shadowsocks").put("server", "proxy.example"))
}
