package ru.ozero.singboxsubscription.parser

import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.TuicBean

class ModernProtocolParserValidationTest {
    private val id = "12345678-1234-1234-1234-123456789abc"

    @Test
    fun `URI supports IPv6 default port encoding and port hopping`() {
        val ipv6 = assertIs<AnyTlsBean>(ModernProtocolParser.uri("anytls://a%2Bb@[2001:db8::1]#My%20node"))
        assertEquals("2001:db8::1", ipv6.serverAddress)
        assertEquals(443, ipv6.serverPort)
        assertEquals("a+b", ipv6.password)
        assertEquals("My node", ipv6.name)
        val hopping = assertIs<Hysteria2Bean>(ModernProtocolParser.uri("hy2://secret@example.org:8000-8002,9000"))
        assertEquals(8000, hopping.serverPort)
        assertEquals("8000-8002,9000", hopping.serverPorts)
    }

    @Test
    fun `IPv6 port survives an empty query and optional root path`() {
        val endpoint = "anytls://secret@[2001:db8::1]:8443/"
        val bean = assertIs<AnyTlsBean>(ModernProtocolParser.uri("$endpoint?#Node"))
        assertEquals("2001:db8::1", bean.serverAddress)
        assertEquals(8443, bean.serverPort)
        assertEquals("Node", bean.name)
        assertEquals("", ModernProtocolParser.uri("$endpoint?sni").sni)
    }

    @Test
    fun `URI preserves TUIC and AnyTLS options`() {
        val tuic = assertIs<TuicBean>(
            ModernProtocolParser.uri(
                "tuic://$id:secret@example.org?udp_over_stream=true&zero_rtt_handshake=1&heartbeat=10s",
            ),
        )
        assertEquals(id, tuic.uuid)
        assertTrue(tuic.udpOverStream)
        assertTrue(tuic.zeroRttHandshake)
        assertEquals("10s", tuic.heartbeat)
        val any = assertIs<AnyTlsBean>(
            ModernProtocolParser.uri(
                "anytls://secret@example.org?idle_session_check_interval=10s&idle_session_timeout=30s" +
                    "&min_idle_session=2&allow_insecure=false",
            ),
        )
        assertEquals("10s", any.idleSessionCheckInterval)
        assertEquals("30s", any.idleSessionTimeout)
        assertEquals(2, any.minIdleSession)
    }

    @Test
    fun `URI rejects malformed endpoints queries and unsafe settings`() {
        val invalid = listOf(
            "hy2://example.org:443", "hy2://@example.org:443", "hy2://secret@:443",
            "hy2://secret@[::1", "hy2://secret@[::1]bad", "hy2://secret@example.org:80:90",
            "hy2://secret@example.org:0", "hy2://secret@example.org:65536",
            "hy2://secret@example.org/path", "hy2://secret@example.org?sni=a&sni=b",
            "hy2://secret@example.org?=value", "hy2://secret@example.org?insecure=true",
            "hy2://secret@example.org?insecure=maybe", "tuic://secret@example.org",
            "hy2://secret@example.org?heartbeat=10s", "tuic://$id:secret@example.org?obfs=salamander",
            "tuic://$id:secret@example.org:8000-8002", "anytls://secret@example.org?allow_insecure=1",
            "anytls://secret@example.org?min_idle_session=not-a-number", "other://secret@example.org",
        )
        invalid.forEach { link -> assertFails(link) { ModernProtocolParser.uri(link) } }
    }

    @Test
    fun `JSON preserves optional protocol settings and TLS arrays`() {
        val hy = assertIs<Hysteria2Bean>(
            ModernProtocolParser.json(
                JSONObject(
                    """{"type":"hysteria2","server":"example.org","server_ports":["8000:8002","9000"],
                        "password":"secret","hop_interval":"10s","up_mbps":12,"down_mbps":25,
                        "obfs":{"type":"salamander","password":"mask"},"network":"udp",
                        "tls":{"enabled":true,"server_name":"cert.example","alpn":["h3"]}}""",
                ),
            ),
        )
        assertEquals(8000, hy.serverPort)
        assertEquals("8000:8002,9000", hy.serverPorts)
        assertEquals("salamander", hy.obfs)
        assertEquals("mask", hy.obfsPassword)
        assertEquals("h3", hy.alpn)
        val tuic = assertIs<TuicBean>(
            ModernProtocolParser.json(
                JSONObject(
                    """{"type":"tuic","server":"example.org","server_port":443,"uuid":"$id",
                        "password":"secret","udp_over_stream":true,"zero_rtt_handshake":true,
                        "congestion_control":"bbr","heartbeat":"10s","tls":{"enabled":true}}""",
                ),
            ),
        )
        assertTrue(tuic.udpOverStream)
        assertTrue(tuic.zeroRttHandshake)
        assertEquals("bbr", tuic.congestionControl)
    }

    @Test
    fun `AnyTLS JSON preserves session options and treats explicit null fields as absent`() {
        val bean = assertIs<AnyTlsBean>(
            ModernProtocolParser.json(
                JSONObject(
                    """{"type":"anytls","tag":null,"server":"example.org","server_port":443,
                        "password":"secret","idle_session_check_interval":"12s","idle_session_timeout":"35s",
                        "min_idle_session":2,"tls":{"enabled":true,"server_name":null,"alpn":["h2"]}}""",
                ),
            ),
        )
        assertEquals("", bean.name)
        assertEquals("", bean.sni)
        assertEquals("h2", bean.alpn)
        assertEquals("12s", bean.idleSessionCheckInterval)
        assertEquals("35s", bean.idleSessionTimeout)
        assertEquals(2, bean.minIdleSession)
    }

    @Test
    fun `JSON rejects missing disabled or unsupported TLS and ambiguous settings`() {
        val invalid = listOf(
            """{"server":"example.org"}""",
            """{"type":"unknown"}""",
            """{"type":"anytls","unknown":true}""",
            """{"type":"anytls"}""",
            """{"type":"anytls","tls":{"enabled":false}}""",
            """{"type":"anytls","tls":{"enabled":true,"insecure":true}}""",
            """{"type":"anytls","tls":{"enabled":true,"unknown":true}}""",
            """{"type":"hysteria2","server_port":443,"server_ports":["443"],"tls":{"enabled":true}}""",
            """{"type":"hysteria2","obfs":{"unknown":true},"tls":{"enabled":true}}""",
            """{"type":"hysteria2","obfs":"salamander","tls":{"enabled":true}}""",
        )
        invalid.forEach { json -> assertFails(json) { ModernProtocolParser.json(JSONObject(json)) } }
    }

    @Test
    fun `YAML preserves aliases arrays numeric values and transport flags`() {
        val hy = assertIs<Hysteria2Bean>(
            ModernProtocolParser.yaml(
                mapOf(
                    "type" to "hy2", "server" to "example.org", "ports" to listOf("8000-8002", "9000"),
                    "password" to "secret", "up" to "12", "down" to 25, "udp" to false,
                    "servername" to "cert.example", "alpn" to listOf("h3", "h2"),
                ),
            ),
        )
        assertEquals(8000, hy.serverPort)
        assertEquals("tcp", hy.network)
        assertEquals(12, hy.upMbps)
        assertEquals(25, hy.downMbps)
        assertEquals("cert.example", hy.sni)
        assertEquals("h3,h2", hy.alpn)
        val tuic = assertIs<TuicBean>(
            ModernProtocolParser.yaml(mapOf("type" to "tuic", "congestion-control" to "bbr", "udp" to false)),
        )
        assertEquals("bbr", tuic.congestionControl)
        assertEquals("tcp", tuic.network)
    }

    @Test
    fun `TUIC accepts numeric flags and preserves a scalar ALPN list`() {
        val tuic = assertIs<TuicBean>(
            ModernProtocolParser.yaml(
                mapOf(
                    "type" to "tuic", "server" to "tuic.example", "port" to 443, "uuid" to id,
                    "password" to "secret", "alpn" to "h3,h2", "udp" to 1,
                    "skip-cert-verify" to 0, "allowInsecure" to "0", "udp-over-stream" to 1,
                ),
            ),
        )
        assertEquals("h3,h2", tuic.alpn)
        assertEquals("", tuic.network)
        assertTrue(tuic.udpOverStream)
    }

    @Test
    fun `YAML rejects conflicts unsupported fields and incorrect value types`() {
        val invalid = listOf(
            mapOf("type" to "unknown"),
            mapOf("type" to "anytls", "unknown" to true),
            mapOf("type" to "anytls", "skip-cert-verify" to true),
            mapOf("type" to "anytls", "allowInsecure" to "1"),
            mapOf("type" to "anytls", "sni" to "a", "servername" to "b"),
            mapOf("type" to "tuic", "congestion-controller" to "bbr", "congestion-control" to "cubic"),
            mapOf("type" to "tuic", "udp" to true, "network" to "udp"),
            mapOf("type" to "anytls", "udp" to false),
            mapOf("type" to "anytls", "password" to 42),
            mapOf("type" to "anytls", "alpn" to listOf(1)),
            mapOf("type" to "anytls", "alpn" to 1),
            mapOf("type" to "anytls", "min-idle-session" to true),
            mapOf("type" to "anytls", "udp" to "sometimes"),
        )
        invalid.forEach { fields -> assertFails(fields.toString()) { ModernProtocolParser.yaml(fields) } }
    }
}
