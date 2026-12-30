package ru.ozero.desktop.engines.gfvpn

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.singboxfmt.V2RayFmt
import ru.ozero.singboxfmt.VLESSBean

class ImportedXhttpXrayConfigTest {
    private val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val credentials = SocksCredentials("user", "secret")
    private val base = "vless://$id@node.example:443?type=xhttp"

    @Test
    fun tlsWithoutSniUsesHostHeaderBeforeServerAddress() {
        val bean = V2RayFmt.parseVLESS(
            "vless://$id@192.0.2.10:443?type=xhttp&security=tls&host=front.example",
        )
        val config = JSONObject(ImportedXhttpXrayConfig.build(bean, 12345, credentials))
        val tls = config.getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertEquals("front.example", tls.getString("serverName"))
    }

    @Test
    fun tlsProfileUsesExistingBuilder() {
        val bean = V2RayFmt.parseVLESS(
            base + "&security=tls&sni=tls.example&fp=firefox&alpn=h2,http%2F1.1" +
                "&host=front.example&path=%2Ftest&mode=packet-up" +
                "&extra=%7B%22noSSEHeader%22%3Atrue%2C%22xPaddingObfsMode%22%3Afalse%7D#Selected",
        )
        val node = ImportedXhttpXrayConfig.node(bean)
        assertEquals("Selected", node.name)
        val raw = ImportedXhttpXrayConfig.build(bean, 12345, credentials)
        assertEquals(
            JSONObject(GfVpnRuntimeConfigs.xray(node, 12345, credentials)).toString(),
            JSONObject(raw).toString(),
        )
        val config = JSONObject(raw)
        assertEquals(1, config.getJSONArray("inbounds").length())
        assertEquals(1, config.getJSONArray("outbounds").length())
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        val user = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals(id, user.getString("id"))
        assertEquals("", user.optString("flow"))
        val stream = outbound.getJSONObject("streamSettings")
        assertEquals("xhttp", stream.getString("network"))
        val tls = stream.getJSONObject("tlsSettings")
        assertEquals("tls.example", tls.getString("serverName"))
        assertEquals("firefox", tls.getString("fingerprint"))
        assertEquals("h2", tls.getJSONArray("alpn").getString(0))
        val xhttp = stream.getJSONObject("xhttpSettings")
        assertEquals("/test", xhttp.getString("path"))
        assertEquals("front.example", xhttp.getString("host"))
        assertEquals("packet-up", xhttp.getString("mode"))
        assertTrue(xhttp.getBoolean("noSSEHeader"))
        assertFalse(xhttp.getBoolean("xPaddingObfsMode"))
        assertFalse(xhttp.has("extra"))
    }

    @Test
    fun realityAndAliasPreserveParameters() {
        val bean = V2RayFmt.parseVLESS(
            base.replace("type=xhttp", "type=splithttp") +
                "&security=reality&sni=real.example&fp=chrome" +
                "&pbk=Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw&sid=abcd&mode=stream-one",
        )
        val config = JSONObject(ImportedXhttpXrayConfig.build(bean, 12345, credentials))
        val stream = config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
        val reality = stream.getJSONObject("realitySettings")
        assertEquals("real.example", reality.getString("serverName"))
        assertEquals("chrome", reality.getString("fingerprint"))
        assertEquals("Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw", reality.getString("publicKey"))
        assertEquals("abcd", reality.getString("shortId"))
        assertEquals("stream-one", stream.getJSONObject("xhttpSettings").getString("mode"))
    }

    @Test
    fun unsupportedSettingsAreRejected() {
        val mutations: List<(VLESSBean) -> Unit> = listOf(
            { it.type = "ws" }, { it.security = "none" }, { it.allowInsecure = true },
            { it.encryption = "future" }, { it.flow = "future" }, { it.flow = "xtls-rprx-vision" },
            { it.flow = "xtls-rprx-vision-udp443" }, { it.utlsFingerprint = "future" },
            { it.splithttpMode = "future" }, { it.splithttpExtra = "{broken}" },
            { it.splithttpExtra = "{\"downloadSettings\":{}}" }, { it.certificates = "custom" },
            { it.pinnedPeerCertificateSha256 = "pin" }, { it.echEnabled = true },
            { it.mtlsCertificate = "certificate" }, { it.mux = true }, { it.packetEncoding = "xudp" },
            { it.realityPublicKey = "key" }, { it.serverPort = 0 }, { it.uuid = "not-a-uuid" },
        )
        mutations.forEach { mutate ->
            val bean = V2RayFmt.parseVLESS("$base&security=tls")
            mutate(bean)
            assertThrows(IllegalArgumentException::class.java) {
                ImportedXhttpXrayConfig.build(bean, 12345, credentials)
            }
        }
        val reality = V2RayFmt.parseVLESS("$base&security=reality&sni=real.example")
        assertThrows(IllegalArgumentException::class.java) { ImportedXhttpXrayConfig.node(reality) }
        val validReality = "$base&security=reality&sni=real.example&fp=chrome" +
            "&pbk=Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw&sid=abcd"
        listOf<(VLESSBean) -> Unit>(
            { it.alpn = "h2" }, { it.realityFingerprint = "future" },
            { it.utlsFingerprint = "firefox" }, { it.realityPublicKey = "bad" },
            { it.realityShortId = "xyz" },
        ).forEach { mutate ->
            val bean = V2RayFmt.parseVLESS(validReality)
            mutate(bean)
            assertThrows(IllegalArgumentException::class.java) { ImportedXhttpXrayConfig.node(bean) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ImportedXhttpXrayConfig.build(V2RayFmt.parseVLESS("$base&security=tls"), 0, credentials)
        }
    }
}
