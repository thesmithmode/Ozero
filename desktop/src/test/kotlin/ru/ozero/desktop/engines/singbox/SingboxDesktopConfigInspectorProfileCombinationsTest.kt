package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class SingboxDesktopConfigInspectorProfileCombinationsTest {
    @ParameterizedTest(name = "listen={0}, endpoint={2}, skip={4}")
    @MethodSource("profiles")
    fun `nested endpoint normalization deduplicates aliases and ignores non endpoint branches`(
        listen: String,
        expectedListen: String,
        server: String,
        normalized: String,
        ignoredType: String,
    ) {
        val endpoint = JSONObject().put("server", server)
        val duplicate = JSONObject().put("server", normalized)
        val ignored = JSONObject().put("type", ignoredType).put("server", JSONObject.NULL)
        val nested = JSONArray().put(endpoint).put(ignored).put(JSONArray().put(duplicate)).put(false)
        val outbound = JSONObject().put("type", "proxy").put("options", JSONObject().put("peers", nested))
        val profile = profile(listen, outbound)

        val inspection = SingboxDesktopConfigInspector.inspect(profile)

        assertEquals(profile, inspection.sourceJson)
        assertEquals(expectedListen, inspection.socksHost)
        assertEquals(65535, inspection.socksPort)
        assertEquals(listOf(normalized), inspection.upstreamHosts)
        assertFalse(inspection.toString().contains(server))
    }

    @ParameterizedTest(name = "invalid host {index}, location={0}")
    @MethodSource("invalidEndpoints")
    fun `invalid addresses fail in either profile location without retaining the input`(
        location: String,
        host: String,
    ) {
        val outbound = JSONObject().put("type", "proxy")
            .put("server", if (location == "server") host else "proxy.example")
        val source = profile(if (location == "listen") host else "localhost", outbound)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopConfigInspector.inspect(source)
        }

        assertNull(failure.cause)
        assertFalse(failure.message.orEmpty().contains(source))
    }

    private fun profile(listen: String, outbound: JSONObject): String {
        val inbound = JSONObject().put("type", "socks").put("listen", listen).put("listen_port", 65535)
        return JSONObject().put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(outbound)).toString()
    }

    companion object {
        @JvmStatic
        fun profiles() = mapOf(
            "LoCaLhOsT" to "127.0.0.1",
            "127.0.0.255" to "127.0.0.255",
            "0:0:0:0:0:0:0:1" to "::1",
            "::0.0.0.1" to "::1",
        ).flatMap { (listen, expected) ->
            mapOf(
                "EXAMPLE.org." to "example.org",
                "bücher.example" to "xn--bcher-kva.example",
                "2001:DB8::192.0.2.1" to "2001:db8:0:0:0:0:c000:201",
                "0:0:0:0:0:ffff:192.0.2.1" to "0:0:0:0:0:ffff:c000:201",
                "192.0.2.255" to "192.0.2.255",
            ).flatMap { (host, canonical) ->
                listOf("DIRECT", "block", "dns", "Selector", "urltest").map { skipped ->
                    Arguments.of(listen, expected, host, canonical, skipped)
                }
            }
        }

        @JvmStatic
        fun invalidEndpoints() = listOf("listen", "server").flatMap { field ->
            listOf(
                " ", " localhost", "localhost ", "256.0.0.1", "127.01.0.1", "127.0.0", "127..0.1",
                ":::1", "1::2::3", "1:2:3:4:5:6:7:", ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7",
                "1::2:", ":1::2", "1:2:3:4:5:6:7:::",
                "1:2:3:4:5:6:7:8::", "12345::1", "::ffff:300.0.0.1", "1.2.3.4::1", "::1.2.3.4:5",
                "::1%lo", "a".repeat(254), "a".repeat(64) + ".example", "example..org", "-host.example",
            ).map { host -> Arguments.of(field, host) }
        }
    }
}
