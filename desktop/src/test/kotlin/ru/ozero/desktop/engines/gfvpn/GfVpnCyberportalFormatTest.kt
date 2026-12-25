package ru.ozero.desktop.engines.gfvpn

import java.util.Base64
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials

class GfVpnCyberportalFormatTest {
    private val origin = GfVpnPublicSource.CYBERPORTAL_ORIGIN
    private val url = "$origin/CP-001"

    private fun vmess(sni: String, host: String, name: String, network: String = "ws"): String {
        val json = JSONObject().put("v", "2").put("ps", name).put("add", "origin.example")
            .put("id", "b831381d-6324-4d53-ad4f-8cda48b30811").put("port", "443").put("aid", "0")
            .put("type", "none").put("net", network).put("path", "/vpn").put("tls", "tls")
            .put("sni", sni).put("host", host).put("scy", "auto")
        val bytes = json.toString().toByteArray()
        val marker = bytes.indexOf('!'.code.toByte())
        if (marker >= 0) bytes[marker] = 0xff.toByte()
        return "vmess://" + Base64.getEncoder().encodeToString(bytes)
    }

    @Test
    fun grpcAuthoritySurvivesPackRefreshAndIpPinningWithoutChangingTlsName() {
        val id = "b831381d-6324-4d53-ad4f-8cda48b30811"
        val body = listOf(
            "vless://$id@origin.example:443?type=grpc&security=tls&sni=tls.example" +
                "&authority=rpc.example%3A443&serviceName=%2Fvpn#VLESS",
            vmess("tls.example", "rpc.example:443", "VMess", network = "grpc"),
        ).joinToString("\n")
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> body })
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url)), 42)
        val nodes = GfVpnV2Catalog().startNodes(result.settings)
        assertEquals(2, nodes.size)
        nodes.forEach { node ->
            val pinned = node.withIpv4Address("192.0.2.5")
            val config = JSONObject(GfVpnRuntimeConfigs.xray(pinned, 1080, SocksCredentials("user", "test")))
            val outbound = config.getJSONArray("outbounds").getJSONObject(0)
            val server = outbound.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            assertEquals("192.0.2.5", server.getString("address"))
            val stream = outbound.getJSONObject("streamSettings")
            assertEquals("tls.example", stream.getJSONObject("tlsSettings").getString("serverName"))
            val grpc = stream.getJSONObject("grpcSettings")
            assertEquals("rpc.example:443", grpc.getString("authority"))
            assertEquals("/vpn", grpc.getString("serviceName"))
        }
    }

    @Test
    fun malformedDisplayBytesDoNotDropSecureNodesOrRelaxAddressAndTransportValidation() {
        val body = listOf(
            vmess("", "ws.example", "DE !"),
            vmess("tls.example", "", "NL"),
            vmess("invalid!.example", "ws.example", "Reject"),
            vmess("tls.example", "invalid!.example", "Reject"),
            "hy2://fixture@udp.example:443?skip-cert-verify=true#Bad",
            "trojan://fixture@bad.example:443?skip-cert-verify=1#Bad",
        ).joinToString("\n")
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> body })
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url)), 42)
        assertTrue(result.errors.isEmpty())
        val nodes = GfVpnV2Catalog().nodes(result.settings)
        assertEquals(listOf("DE", "NL"), nodes.map { it.country })
        nodes.zip(listOf("ws.example", "tls.example")).forEach { (node, name) ->
            val pinned = node.withIpv4Address("192.0.2.5")
            val config = JSONObject(GfVpnRuntimeConfigs.xray(pinned, 1080, SocksCredentials("user", "test")))
            val stream = config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
            assertEquals(name, stream.getJSONObject("tlsSettings").getString("serverName"))
            assertEquals(name, stream.getJSONObject("wsSettings").getString("host"))
            assertFalse(stream.getJSONObject("tlsSettings").has("allowInsecure"))
        }
    }

    @Test
    fun backupPacksReachTheBoundedCandidateWindowAndRetainCacheOnFailure() {
        val next = "$origin/CP-002"
        var offline = false
        val catalog = GfVpnV2Catalog(
            GfVpnSubscriptionSource { uri, _ ->
                when {
                    offline -> error("Offline")
                    uri.toString() == next -> "trojan://fixture@backup.example:443#Backup"
                    else -> (1..150).joinToString("\n") { "trojan://fixture@primary$it.example:443#P$it" }
                }
            },
        )
        val result = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url, next)), 1)
        val nodes = catalog.nodes(result.settings)
        assertEquals(151, nodes.size)
        assertEquals(listOf("P1", "Backup", "P2"), nodes.take(3).map { it.name })
        offline = true
        val failed = catalog.refresh(result.settings, 2)
        assertEquals(2, failed.errors.size)
        assertTrue(failed.settings.lastRefreshIncomplete)
        assertEquals(nodes, catalog.nodes(failed.settings))
    }
}
