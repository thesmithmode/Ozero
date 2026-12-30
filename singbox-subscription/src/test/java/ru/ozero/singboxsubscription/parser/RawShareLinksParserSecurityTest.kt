package ru.ozero.singboxsubscription.parser

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RawShareLinksParserSecurityTest {
    @Test
    fun `should infer reality security from clash reality opts`() {
        val yaml = """
            proxies:
              - name: Clash Reality
                type: vless
                server: reality.example.com
                port: 443
                uuid: 12345678-1234-1234-1234-123456789abc
                tls: true
                servername: front.example.com
                flow: xtls-rprx-vision
                reality-opts:
                  public-key: sample-public-key
                  short-id: abcd
                client-fingerprint: chrome
        """.trimIndent()

        val result = RawShareLinksParser.parse(yaml)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals("reality", bean.security)
        assertEquals("front.example.com", bean.sni)
        assertEquals("sample-public-key", bean.realityPublicKey)
        assertEquals("abcd", bean.realityShortId)
        assertEquals("xtls-rprx-vision", bean.flow)
    }

    @Test
    fun `should infer tls security for clash trojan without tls flag`() {
        val yaml = """
            proxies:
              - name: Clash Trojan
                type: trojan
                server: trojan.example.com
                port: 443
                password: secret
                sni: trojan-sni.example.com
        """.trimIndent()

        val result = RawShareLinksParser.parse(yaml)

        assertEquals(1, result.size)
        val bean = result.first() as TrojanBean
        assertEquals("tls", bean.security)
        assertEquals("trojan-sni.example.com", bean.sni)
    }

    @Test
    fun `should parse vless reality outbound from sing-box json`() {
        val json = """
            {
              "outbounds": [
                {
                  "type": "vless",
                  "tag": "Sample Reality",
                  "server": "proxy.example.com",
                  "server_port": 443,
                  "uuid": "12345678-1234-1234-1234-123456789abc",
                  "flow": "xtls-rprx-vision",
                  "packet_encoding": "xudp",
                  "tls": {
                    "enabled": true,
                    "server_name": "front.example.com",
                    "utls": {
                      "enabled": true,
                      "fingerprint": "chrome"
                    },
                    "reality": {
                      "enabled": true,
                      "public_key": "sample-public-key",
                      "short_id": "abcd"
                    }
                  }
                }
              ]
            }
        """.trimIndent()

        val result = RawShareLinksParser.parse(json)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals("Sample Reality", bean.name)
        assertEquals("proxy.example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("xtls-rprx-vision", bean.flow)
        assertEquals("xudp", bean.packetEncoding)
        assertEquals("reality", bean.security)
        assertEquals("front.example.com", bean.sni)
        assertEquals("sample-public-key", bean.realityPublicKey)
        assertEquals("abcd", bean.realityShortId)
    }

    @Test
    fun `should parse sing-box websocket early data fields without numeric type leak`() {
        val json = """
            {
              "outbounds": [
                {
                  "type": "vless",
                  "tag": "WS Early",
                  "server": "proxy.example.com",
                  "server_port": 443,
                  "uuid": "12345678-1234-1234-1234-123456789abc",
                  "transport": {
                    "type": "ws",
                    "path": "/ws",
                    "max_early_data": 2048,
                    "early_data_header_name": 1
                  }
                }
              ]
            }
        """.trimIndent()

        val result = RawShareLinksParser.parse(json)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals(2048, bean.maxEarlyData)
        assertEquals("1", bean.earlyDataHeaderName)
    }

    @Test
    fun `should parse vless uri ed as max early data and eh as header name`() {
        val uri = "vless://12345678-1234-1234-1234-123456789abc@proxy.example.com:443" +
            "?type=ws&security=tls&host=front.example.com&ed=2048&eh=Sec-WebSocket-Protocol" +
            "&allowInsecure=1#WS"

        val result = RawShareLinksParser.parse(uri)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals(2048, bean.maxEarlyData)
        assertEquals("Sec-WebSocket-Protocol", bean.earlyDataHeaderName)
        assertTrue(bean.allowInsecure)
    }

    @Test
    fun `should parse vless xhttp link with raw braces query fallback`() {
        val uri = "vless://12345678-1234-1234-1234-123456789abc@xhttp.example.com:443" +
            "?type=xhttp&security=reality&host=front.example.com&path=/x&mode=stream-up" +
            "&pbk=sample-public-key&sid=abcd&extra={bad-but-common}#XHTTP"

        val result = RawShareLinksParser.parse(uri)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals("xhttp.example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("splithttp", bean.type)
        assertEquals("front.example.com", bean.host)
        assertEquals("/x", bean.path)
        assertEquals("reality", bean.security)
        assertEquals("sample-public-key", bean.realityPublicKey)
        assertEquals("abcd", bean.realityShortId)
    }

    @Test
    fun `should parse fallback authority before path when raw query contains braces`() {
        val uri = "vless://12345678-1234-1234-1234-123456789abc@example.com:443/ws" +
            "?type=ws&path=/ws&extra={bad-but-common}#WS"

        val result = RawShareLinksParser.parse(uri)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals("example.com", bean.serverAddress)
        assertEquals(443, bean.serverPort)
        assertEquals("ws", bean.type)
        assertEquals("/ws", bean.path)
    }

    @Test
    fun `should infer reality from clash reality opts`() {
        val yaml = """
            proxies:
              - name: Reality Clash
                type: vless
                server: proxy.example.com
                port: 443
                uuid: 12345678-1234-1234-1234-123456789abc
                tls: true
                servername: front.example.com
                reality-opts:
                  public-key: sample-public-key
                  short-id: abcd
        """.trimIndent()

        val result = RawShareLinksParser.parse(yaml)

        assertEquals(1, result.size)
        val bean = result.first() as VLESSBean
        assertEquals("reality", bean.security)
        assertEquals("sample-public-key", bean.realityPublicKey)
        assertEquals("abcd", bean.realityShortId)
    }

    @Test
    fun `should default clash trojan to tls`() {
        val yaml = """
            proxies:
              - name: Trojan Clash
                type: trojan
                server: trojan.example.com
                port: 443
                password: sample-password
                sni: front.example.com
                skip-cert-verify: true
        """.trimIndent()

        val result = RawShareLinksParser.parse(yaml)

        assertEquals(1, result.size)
        val bean = result.first() as TrojanBean
        assertEquals("tls", bean.security)
        assertEquals("front.example.com", bean.sni)
        assertTrue(bean.allowInsecure)
    }

}
