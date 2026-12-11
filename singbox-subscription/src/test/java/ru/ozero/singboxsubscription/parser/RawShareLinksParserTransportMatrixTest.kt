package ru.ozero.singboxsubscription.parser

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals

class RawShareLinksParserTransportMatrixTest {
    @Test
    fun `space and tab delimiters separate inline share links while preserving names`() {
        val first = "trojan://one@first.example:443#First"
        val second = "trojan://two@second.example:443#Second"
        for (separator in listOf(" ", "\t")) {
            val beans = RawShareLinksParser.parse(first + separator + second)
            assertEquals(listOf("First", "Second"), beans.map { it.name })
            assertEquals(listOf("first.example", "second.example"), beans.map { it.serverAddress })
        }
    }

    @Test
    fun `sing-box transport host variants preserve array values and header precedence`() {
        val cases = listOf(
            TransportCase("string host", "edge.example.com", null, "edge.example.com"),
            TransportCase(
                "array host",
                JSONArray().put("first.example.com").put("second.example.com"),
                null,
                "first.example.com,second.example.com",
            ),
            TransportCase(
                "array host filters blanks",
                JSONArray().put("").put("edge.example.com"),
                null,
                "edge.example.com",
            ),
            TransportCase(
                "upper-case host header overrides host",
                "transport.example.com",
                JSONObject().put("Host", "header.example.com"),
                "header.example.com",
            ),
            TransportCase(
                "lower-case host header is a fallback",
                JSONArray().put("transport.example.com"),
                JSONObject().put("host", "header.example.com"),
                "header.example.com",
            ),
            TransportCase(
                "empty host array",
                JSONArray(),
                null,
                "",
            ),
        )

        cases.forEach { case ->
            val transport = JSONObject()
                .put("type", "ws")
                .put("host", case.host)
            case.headers?.let { transport.put("headers", it) }
            val json = JSONObject()
                .put(
                    "outbounds",
                    JSONArray().put(
                        JSONObject()
                            .put("type", "vless")
                            .put("server", "proxy.example.com")
                            .put("server_port", 443)
                            .put("uuid", "12345678-1234-1234-1234-123456789abc")
                            .put("transport", transport),
                    ),
                )

            val parsed = RawShareLinksParser.parse(json.toString()).single() as VLESSBean

            assertEquals("ws", parsed.type, case.name)
            assertEquals(case.expectedHost, parsed.host, case.name)
        }
    }

    @Test
    fun `sing-box transport uses network fallback when nested transport is absent or not an object`() {
        val cases = listOf(
            "absent transport" to null,
            "non-object transport" to JSONArray().put("invalid"),
        )

        cases.forEach { (name, transport) ->
            val outbound = JSONObject()
                .put("type", "vless")
                .put("server", "proxy.example.com")
                .put("server_port", 443)
                .put("uuid", "12345678-1234-1234-1234-123456789abc")
                .put("network", "grpc")
            transport?.let { outbound.put("transport", it) }
            val parsed = RawShareLinksParser.parse(
                JSONObject().put("outbounds", JSONArray().put(outbound)).toString(),
            ).single() as VLESSBean

            assertEquals("grpc", parsed.type, name)
        }
    }

    private data class TransportCase(
        val name: String,
        val host: Any,
        val headers: JSONObject?,
        val expectedHost: String,
    )
}
