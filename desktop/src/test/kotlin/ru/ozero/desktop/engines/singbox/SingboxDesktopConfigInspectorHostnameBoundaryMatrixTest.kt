package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxDesktopConfigInspectorHostnameBoundaryMatrixTest {
    @Test
    fun `endpoint host normalization accepts DNS label and total length boundaries`() {
        val longestHost = listOf(
            "a".repeat(63),
            "b".repeat(63),
            "c".repeat(63),
            "d".repeat(61),
        ).joinToString(".")
        assertEquals(253, longestHost.length)

        val cases = listOf(
            "BÜCHER.Example." to "xn--bcher-kva.example",
            "first-node.Example" to "first-node.example",
            "a".repeat(63) + ".example" to "a".repeat(63) + ".example",
            longestHost to longestHost,
        )
        cases.forEach { (host, expected) ->
            assertEquals(listOf(expected), inspect(host).upstreamHosts, "input=$host")
        }
    }

    @Test
    fun `endpoint host normalization rejects empty invalid and overlong DNS labels`() {
        val overlongTotal = listOf("a".repeat(63), "b".repeat(63), "c".repeat(63), "d".repeat(63))
            .joinToString(".")
        assertEquals(255, overlongTotal.length)

        val invalidHosts = listOf(
            "",
            " example.test",
            "example.test ",
            ".example.test",
            "example..test",
            "example.test..",
            "-edge.example",
            "edge-.example",
            "_service.example",
            "a".repeat(64) + ".example",
            overlongTotal,
            "invalid/name.example",
            "2001:db8::10000",
            List(25) { "bücher" }.joinToString("."),
        )

        invalidHosts.forEach { host ->
            assertThrows(IllegalArgumentException::class.java, { inspect(host) }, "host=$host")
        }
    }

    @Test
    fun `numeric IPv4-looking endpoints require four canonical octets`() {
        val accepted = listOf(
            "0.0.0.0" to "0.0.0.0",
            "192.0.2.255" to "192.0.2.255",
        )
        accepted.forEach { (host, expected) ->
            assertEquals(listOf(expected), inspect(host).upstreamHosts)
        }

        val invalid = listOf(
            "192.000.2.1",
            "192.0.2",
            "192.0.2.1.5",
            "256.0.2.1",
            "999.999.999.999",
        )
        invalid.forEach { host ->
            assertThrows(IllegalArgumentException::class.java, { inspect(host) }, "host=$host")
        }
    }

    private fun inspect(host: String): SingboxDesktopConfigInspection =
        SingboxDesktopConfigInspector.inspect(
            JSONObject()
                .put(
                    "inbounds",
                    JSONArray().put(
                        JSONObject().put("type", "socks").put("listen", "127.0.0.1").put("listen_port", 1080),
                    ),
                )
                .put(
                    "outbounds",
                    JSONArray().put(JSONObject().put("type", "shadowsocks").put("server", host)),
                )
                .toString(),
        )
}
