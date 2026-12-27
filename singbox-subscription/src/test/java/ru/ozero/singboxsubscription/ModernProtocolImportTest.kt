package ru.ozero.singboxsubscription

import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxconfig.PersistedProfileRecovery
import ru.ozero.singboxconfig.RecoveryResult
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.PortableProfileJson
import ru.ozero.singboxsubscription.parser.RawShareLinksParser

class ModernProtocolImportTest {
    private val id = "12345678-1234-1234-1234-123456789abc"

    @Test
    fun `unescaped share label and clash udp option retain supported behavior`() {
        val bean = RawShareLinksParser.parse("hy2://secret@hy.example:443#🇩🇪 Germany West").single()
        assertEquals("🇩🇪 Germany West", bean.name)
        val yaml = """proxies:
  - {name: HY, type: hysteria2, server: hy.example, port: 443, password: secret, udp: true}
  - {name: Any, type: anytls, server: any.example, port: 443, password: secret, udp: true}
"""
        assertEquals(2, RawShareLinksParser.parse(yaml).size)
        assertTrue(RawShareLinksParser.parse(yaml.replace("udp: true", "udp: false")).none { it.name == "Any" })
    }

    @Test
    fun `URI profiles survive storage and preserve protocol options in generated outbounds`() {
        val links = listOf(
            "hy2://pass%3Aword@hy.example:443?sni=cert.example&obfs=salamander&obfs-password=mask#HY",
            "hysteria2://secret@hy2.example:8443?sni=cert.example#HY2",
            "tuic://$id:secret@tuic.example:443?congestion_control=bbr&udp_relay_mode=quic" +
                "&alpn=h3&sni=cert.example#TUIC",
            "anytls://secret@any.example:443?sni=cert.example&alpn=h2#AnyTLS",
        )
        val beans = RawShareLinksParser.parse(links.joinToString("\n"))
        assertEquals(4, beans.size)
        assertEquals(listOf(4, 4, 5, 6), beans.map { RawUpdater.protocolTypeOf(it) })
        val outputs = beans.map { bean ->
            val blob = KryoSerializer.serialize(bean)
            assertIs<RecoveryResult.Success>(PersistedProfileRecovery.recover(blob, RawUpdater.protocolTypeOf(bean)))
            val restored = PortableProfileJson.decode(PortableProfileJson.encode(bean))
            val root = JSONObject(ConfigBuilder.buildSingboxConfig(restored))
            root.getJSONArray("outbounds").getJSONObject(0)
        }
        assertEquals("hysteria2", outputs[0].getString("type"))
        assertEquals("pass:word", outputs[0].getString("password"))
        assertEquals("salamander", outputs[0].getJSONObject("obfs").getString("type"))
        assertEquals("mask", outputs[0].getJSONObject("obfs").getString("password"))
        assertEquals("tuic", outputs[2].getString("type"))
        assertEquals(id, outputs[2].getString("uuid"))
        assertEquals("bbr", outputs[2].getString("congestion_control"))
        assertEquals("quic", outputs[2].getString("udp_relay_mode"))
        assertEquals("anytls", outputs[3].getString("type"))
        assertEquals("cert.example", outputs[3].getJSONObject("tls").getString("server_name"))
    }

    @Test
    fun `sing box JSON and clash YAML preserve modern fields`() {
        val json = """{"outbounds":[
          {"type":"hysteria2","server":"hy.example","server_port":443,"password":"secret",
           "up_mbps":12,"tls":{"enabled":true,"server_name":"cert.example"}},
          {"type":"anytls","server":"any.example","server_port":443,"password":"secret",
           "idle_session_timeout":"45s","tls":{"enabled":true}}]}"""
        val yaml = """proxies:
  - {name: TUIC, type: tuic, server: tuic.example, port: 443, uuid: $id,
      password: secret, congestion-controller: bbr, udp-relay-mode: native, sni: cert.example}
  - {name: HY, type: hysteria2, server: hy.example, port: 443, password: secret,
      sni: cert.example, obfs: salamander, obfs-password: mask}
"""
        val jsonBeans = RawShareLinksParser.parse(json)
        val yamlBeans = RawShareLinksParser.parse(yaml)
        assertEquals(2, jsonBeans.size)
        assertEquals(2, yamlBeans.size)
        val first = JSONObject(ConfigBuilder.buildSingboxConfig(jsonBeans[0]))
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals(12, first.getInt("up_mbps"))
        val second = JSONObject(ConfigBuilder.buildSingboxConfig(jsonBeans[1]))
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals("45s", second.getString("idle_session_timeout"))
        val tuic = JSONObject(ConfigBuilder.buildSingboxConfig(yamlBeans[0])).getJSONArray("outbounds").getJSONObject(0)
        assertEquals("bbr", tuic.getString("congestion_control"))
    }

    @Test
    fun `unsupported and insecure settings are rejected instead of being silently dropped`() {
        val invalid = listOf(
            "hy2://secret@hy.example:443?insecure=1",
            "hy2://secret@hy.example:443?obfs=unknown&obfs-password=mask",
            "tuic://$id:secret@tuic.example:443?udp_relay_mode=unknown",
            "anytls://secret@any.example:443?unknown_option=value",
        )
        assertTrue(invalid.all { RawShareLinksParser.parse(it).isEmpty() })
        val json = """{"outbounds":[{"type":"anytls","server":"example.org","server_port":443,
          "password":"secret","tls":{"enabled":true,"insecure":true}}]}"""
        assertTrue(RawShareLinksParser.parse(json).isEmpty())
    }

    @Test
    fun `only valid port hopping ranges survive JSON and YAML import`() {
        val json = """{"outbounds":[
          {"type":"hysteria2","server":"hy.example","server_ports":["8000:8002"],"password":"secret",
           "tls":{"enabled":true,"server_name":null}},
          {"type":"hysteria2","server":"hy.example","server_ports":["8002:8000"],"password":"secret",
           "tls":{"enabled":true}},
          {"type":"hysteria2","server":"hy.example","server_ports":[],"password":"secret","tls":{"enabled":true}}
        ]}"""
        val yaml = """proxies:
  - {type: hy2, server: hy.example, ports: "8000-8002", password: secret}
  - {type: hy2, server: hy.example, ports: "8002-8000", password: secret}
  - {type: hy2, server: hy.example, password: secret}
"""
        for (subscription in listOf(json, yaml)) {
            var rejected = 0
            val bean = RawShareLinksParser.parse(subscription) { rejected++ }.single()
            assertEquals(2, rejected)
            assertEquals(8000, bean.serverPort)
            val outbound = JSONObject(ConfigBuilder.buildSingboxConfig(bean))
                .getJSONArray("outbounds").getJSONObject(0)
            assertEquals("8000:8002", outbound.getJSONArray("server_ports").getString(0))
        }
    }

    @Test
    fun `conflicting ports do not silently discard a setting`() {
        val json = """{"outbounds":[{"type":"hysteria2","server":"hy.example","server_port":443,
          "server_ports":["8000:9000"],"password":"secret","tls":{"enabled":true}}]}"""
        assertTrue(RawShareLinksParser.parse(json).isEmpty())
    }

    @Test
    fun `invalid modern node does not prevent importing existing supported nodes`() {
        val mixedLinks = "vless://$id@valid.example:443\nanytls://secret@bad.example:443?unknown=value"
        var rejected = 0
        assertEquals(1, RawShareLinksParser.parse(mixedLinks) { rejected++ }.size)
        assertEquals(1, rejected)
        val mixedJson = """{"outbounds":[{"type":"vless","server":"valid.example","server_port":443,"uuid":"$id"},
          {"type":"anytls","server":"bad.example","server_port":443,"password":"secret",
           "tls":{"enabled":true},"unknown":1}]}"""
        rejected = 0
        assertEquals(1, RawShareLinksParser.parse(mixedJson) { rejected++ }.size)
        assertEquals(1, rejected)
        val mixedYaml = """proxies:
  - {type: vless, server: valid.example, port: 443, uuid: $id}
  - {type: anytls, server: bad.example, port: 443, password: secret, unknown: value}
"""
        rejected = 0
        assertEquals(1, RawShareLinksParser.parse(mixedYaml) { rejected++ }.size)
        assertEquals(1, rejected)
    }
}
