package ru.ozero.desktop.engines.gfvpn

import java.util.Base64
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GfVpnShareLinksTest {
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val wgPriv = "aHR0cHM6Ly93d3cueW91dHViZS5jb20vd2F0Y2g/dj1="
    private val wgPub = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

    @Test
    fun vmessUriAndJsonSupportAlternateFieldNamesAndDefaults() {
        val uri = "vmess://$uuid@host.example:65535"
        val defaults = GfVpnShareLinks.parse(uri)
        assertEquals("auto", defaults.encryption)
        assertEquals(65535, defaults.port)
        val node = GfVpnShareLinks.parse(
            "$uri?type=grpc&servicename=rpc&security=&peer=alt.example&insecure=yes&encryption=aes-128-gcm",
        )
        assertEquals("none", node.security)
        assertEquals("rpc", node.serviceName)
        assertEquals("alt.example", node.sni)
        assertEquals("aes-128-gcm", node.encryption)
        assertTrue(node.insecure)
        val json = JSONObject().put("add", "host.example").put("id", uuid).put("port", 65535)
        fun encoded() = "vmess://" + Base64.getEncoder().encodeToString(json.toString().toByteArray())
        val minimal = GfVpnShareLinks.parse(encoded())
        assertEquals("auto", minimal.encryption)
        assertEquals("tcp", minimal.network)
        assertEquals(0, minimal.alterId)
        for (port in listOf(0, 65536)) {
            json.put("port", port)
            assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse(encoded()) }
        }
    }

    @Test
    fun subscriptionSkipsIncompleteCredentialsAndPreservesLegacyOptions() {
        val body = listOf(
            "vmess://invalid@host.example:1",
            "vless://$uuid@host.example:443?security=reality&pbk=",
            "hysteria2://pass@host.example:443?obfs=salamander&obfs-password=",
            "trojan://pass@host.example:0",
            "",
            "\t// omitted",
            "hy2://pass@host.example:443?pinSHA256=first&pinsha256=second",
            "trojan://pass@host.example:1?allowInsecure=true&sni=first&peer=second",
        ).joinToString("\r\n")
        fun encode(value: String) = Base64.getEncoder().encodeToString(value.toByteArray())
        val nodes = GfVpnShareLinks.parseAll(encode(body))
        assertEquals(listOf(GfVpnProtocol.HYSTERIA2, GfVpnProtocol.TROJAN), nodes.map { it.protocol })
        assertEquals("first", nodes.first().pinSha256)
        val lower = GfVpnShareLinks.parse("hy2://pass@host.example:443?pinsha256=AA%3ABB")
        assertEquals("AA:BB", lower.pinSha256)
        assertEquals("first", nodes.last().sni)
        assertTrue(nodes.last().insecure)
        assertTrue(GfVpnShareLinks.parseAll(encode("[Interface]\nPrivateKey = missing")).isEmpty())
    }

    @Test
    fun vlessRealityLinkKeepsAllRealityParameters() {
        val node = GfVpnShareLinks.parse(
            "vless://$uuid@example.com:443?encryption=none&flow=xtls-rprx-vision&security=reality" +
                "&sni=www.microsoft.com&fp=chrome&pbk=Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw" +
                "&sid=6ba85179e30d4fc2&spx=%2F&type=tcp#%F0%9F%87%A9%F0%9F%87%AA%20Frankfurt",
        )
        assertEquals(GfVpnProtocol.VLESS, node.protocol)
        assertEquals("example.com", node.host)
        assertEquals(443, node.port)
        assertEquals("xtls-rprx-vision", node.flow)
        assertEquals("reality", node.security)
        assertEquals("www.microsoft.com", node.sni)
        assertEquals("chrome", node.fingerprint)
        assertEquals("Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw", node.publicKey)
        assertEquals("6ba85179e30d4fc2", node.shortId)
        assertEquals("/", node.spiderX)
        assertEquals("DE", node.country)
        assertEquals(GfVpnRuntimeKind.XRAY, node.protocol.runtime)
    }

    @Test
    fun vlessTransportsAndIpv6Hosts() {
        val ws = GfVpnShareLinks.parse(
            "vless://$uuid@[2001:db8::1]:8443?type=ws&security=tls&path=%2Fws&host=cdn.example#ws",
        )
        assertEquals("2001:db8::1", ws.host)
        assertEquals("ws", ws.network)
        assertEquals("/ws", ws.path)
        assertEquals("cdn.example", ws.hostHeader)
        val grpc = GfVpnShareLinks.parse(
            "vless://$uuid@h.example:443?type=grpc&serviceName=svc&mode=multi&security=tls",
        )
        assertEquals("grpc", grpc.network)
        assertEquals("svc", grpc.serviceName)
        assertEquals("multi", grpc.mode)
        assertEquals("xhttp", GfVpnShareLinks.parse("vless://$uuid@h.example:443?type=splithttp&security=tls").network)
        assertEquals("tcp", GfVpnShareLinks.parse("vless://$uuid@h.example:443?type=raw&security=tls").network)
        assertEquals("xhttp", GfVpnShareLinks.parse("vless://$uuid@h.example:443?type=h2&security=tls").network)
    }

    @Test
    fun vlessRejectsInvalidInputWithReasons() {
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("vless://not-a-uuid@h:443") }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("vless://$uuid@h.example:443?encryption=aes")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("vless://$uuid@h.example:443?type=kcp")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("vless://$uuid@h.example:443?security=xtls")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("vless://$uuid@h.example:443?flow=bogus")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("vless://$uuid@h.example:443?security=reality")
        }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("vless://$uuid@h.example:99999") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("vless://$uuid@[::1:443") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("vless://$uuid@bad host:443") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("ss://abc@h:1") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("vless://" + "a".repeat(9000)) }
    }

    @Test
    fun trojanDefaultsToTlsAndKeepsPasswordColons() {
        val node = GfVpnShareLinks.parse("trojan://p%40ss:w+rd@t.example:443?sni=s.example&alpn=h2,http/1.1&pcs=ab#T")
        assertEquals(GfVpnProtocol.TROJAN, node.protocol)
        assertEquals("p@ss:w+rd", node.secret)
        assertEquals("tls", node.security)
        assertEquals(listOf("h2", "http/1.1"), node.alpn)
        assertEquals("ab", node.pinSha256)
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("trojan://@t.example:443") }
    }

    @Test
    fun vmessBase64JsonVariants() {
        val json = JSONObject()
            .put("v", "2").put("ps", "🇳🇱 NL vmess").put("add", "v.example").put("port", "443").put("id", uuid)
            .put("aid", "0").put("scy", "auto").put("net", "ws").put("type", "none").put("host", "cdn")
            .put("path", "/v").put("tls", "tls").put("sni", "sni.example").put("alpn", "h2").put("fp", "firefox")
        val link = "vmess://" + Base64.getEncoder().encodeToString(json.toString().toByteArray())
        val node = GfVpnShareLinks.parse(link)
        assertEquals(GfVpnProtocol.VMESS, node.protocol)
        assertEquals("NL", node.country)
        assertEquals("ws", node.network)
        assertEquals("tls", node.security)
        assertEquals("", node.headerType)
        val grpc = JSONObject(json.toString()).put("net", "grpc").put("path", "svc").put("type", "multi").put("tls", "")
        val urlSafe = Base64.getUrlEncoder().withoutPadding().encodeToString(grpc.toString().toByteArray())
        val grpcNode = GfVpnShareLinks.parse("vmess://$urlSafe")
        assertEquals("svc", grpcNode.serviceName)
        assertEquals("multi", grpcNode.mode)
        assertEquals("none", grpcNode.security)
        val uriStyle = GfVpnShareLinks.parse("vmess://$uuid@u.example:80?type=tcp#uri")
        assertEquals("auto", uriStyle.encryption)
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("vmess://bm90IGpzb24") }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("vmess://" + Base64.getEncoder().encodeToString("{bad".toByteArray()))
        }
        val brokenFields = listOf(
            "id" to "x",
            "add" to "bad host",
            "port" to "x",
            "port" to "0",
            "net" to "kcp",
            "tls" to "xtls",
        )
        brokenFields.forEach {
            val broken = JSONObject(json.toString()).put(it.first, it.second)
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnShareLinks.parse("vmess://" + Base64.getEncoder().encodeToString(broken.toString().toByteArray()))
            }
        }
    }

    @Test
    fun hysteria2LinksWithObfsPinAndPortHopping() {
        val node = GfVpnShareLinks.parse(
            "hysteria2://user:pass@hy.example:443,20000-30000/?sni=s.example&insecure=1&obfs=salamander" +
                "&obfs-password=ob&pinSHA256=AA%3ABB#HY",
        )
        assertEquals(GfVpnProtocol.HYSTERIA2, node.protocol)
        assertEquals("user:pass", node.secret)
        assertEquals("443,20000-30000", node.portSpec)
        assertTrue(node.insecure)
        assertEquals("AA:BB", node.pinSha256)
        assertEquals("ob", node.obfsPassword)
        assertEquals(GfVpnRuntimeKind.HYSTERIA, node.protocol.runtime)
        assertEquals("1-2", GfVpnShareLinks.parse("hy2://a@h.example:443?mport=1-2").portSpec)
        assertEquals("443", GfVpnShareLinks.parse("hy2://a@h.example:443?mport=bad").portSpec)
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("hy2://@h.example:443") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("hy2://a@h.example:443?obfs=gost") }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("hy2://a@h.example:443?obfs=salamander")
        }
    }

    @Test
    fun wireGuardLinksInV2rayNgAndHiddifyForms() {
        val v2 = GfVpnShareLinks.parse(
            "wireguard://" + wgPriv.replace("/", "%2F").replace("=", "%3D") +
                "@engage.cloudflareclient.com:2408?address=172.16.0.2/32,2606:4700:110:8a36::1" +
                "&publickey=" + wgPub.replace("+", "%2B").replace("/", "%2F") + "&reserved=1,2,3&mtu=1280#WARP",
        )
        assertEquals(GfVpnProtocol.WIREGUARD, v2.protocol)
        assertEquals(wgPriv, v2.secret)
        assertEquals(wgPub, v2.publicKey)
        assertEquals(listOf("172.16.0.2/32", "2606:4700:110:8a36::1/128"), v2.localAddresses)
        assertEquals(listOf(1, 2, 3), v2.reserved)
        assertEquals(1280, v2.mtu)
        assertEquals(GfVpnRuntimeKind.SINGBOX, v2.protocol.runtime)
        val hiddify = GfVpnShareLinks.parse(
            "wg://162.159.192.1:2408?pk=" + wgPriv + "&peer_pk=" + wgPub.replace("+", "%2B") +
                "&local_address=172.16.0.2&reserved=AQID",
        )
        assertEquals("WARP", hiddify.name)
        assertEquals(listOf("172.16.0.2/32"), hiddify.localAddresses)
        assertEquals(listOf(1, 2, 3), hiddify.reserved)
        assertEquals(0, hiddify.mtu)
        val bad = "wg://1.1.1.1:2408?pk=$wgPriv&peer_pk=$wgPub&local_address=172.16.0.2"
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("wg://1.1.1.1:2408?pk=x&peer_pk=$wgPub")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("wg://1.1.1.1:2408?pk=$wgPriv&peer_pk=x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnShareLinks.parse("wg://1.1.1.1:2408?pk=$wgPriv&peer_pk=$wgPub")
        }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("$bad&mtu=100") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("$bad&reserved=1,2") }
        listOf("300.1.1.1/32", "10.0.0.1/40", "fe80::1/129", "10.0.0/24", "10.0.0.1/x").forEach { address ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnShareLinks.parse("wg://1.1.1.1:2408?pk=$wgPriv&peer_pk=$wgPub&address=$address")
            }
        }
    }

    @Test
    fun wireGuardConfFromWarpGenerator() {
        val conf = """
            # generated
            [Interface]
            PrivateKey = $wgPriv
            Address = 172.16.0.2/32, 2606:4700:110:8a36::1/128
            MTU = 1280

            [Peer]
            PublicKey = $wgPub
            AllowedIPs = 0.0.0.0/0
            Endpoint = [2606:4700:d0::a29f:c001]:2408
            Reserved = 9,8,7
        """.trimIndent()
        val nodes = GfVpnShareLinks.parseAll(conf)
        assertEquals(1, nodes.size)
        assertEquals("2606:4700:d0::a29f:c001", nodes[0].host)
        assertEquals(listOf(9, 8, 7), nodes[0].reserved)
        val ipv4Conf = conf.replace("[2606:4700:d0::a29f:c001]", "162.159.192.1")
        val base64Conf = Base64.getEncoder().encodeToString(ipv4Conf.toByteArray())
        assertEquals("162.159.192.1", GfVpnShareLinks.parseAll(base64Conf).single().host)
        assertTrue(GfVpnShareLinks.parseAll("[Interface]\nPrivateKey = $wgPriv").isEmpty())
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnWireGuardLinks.parseConf("[Peer]\nEndpoint = host.example:x")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnWireGuardLinks.parseConf("[Peer]\nEndpoint = bad host:1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnWireGuardLinks.parseConf("[Peer]\nEndpoint = h.example:70000")
        }
    }

    @Test
    fun subscriptionsInPlainAndBase64FormsSkipBrokenLines() {
        val lines = listOf(
            "# comment",
            "vless://$uuid@a.example:443?security=tls#A",
            "vless://$uuid@a.example:443?security=tls#A",
            "broken://x",
            "trojan://pw@b.example:443#B",
            "// note",
        ).joinToString("\r\n")
        assertEquals(2, GfVpnShareLinks.parseAll(lines).size)
        val encoded = Base64.getEncoder().encodeToString(lines.toByteArray())
        assertEquals(2, GfVpnShareLinks.parseAll("\uFEFF" + encoded.chunked(60).joinToString("\n")).size)
        assertTrue(GfVpnShareLinks.parseAll("   ").isEmpty())
        assertTrue(GfVpnShareLinks.parseAll("!!!not base64!!!").isEmpty())
        val binary = Base64.getEncoder().encodeToString(byteArrayOf(0, 1, 2, 3))
        assertTrue(GfVpnShareLinks.parseAll(binary).isEmpty())
        val invalidUtf8 = Base64.getEncoder().encodeToString(byteArrayOf(0xC3.toByte(), 0x28))
        assertTrue(GfVpnShareLinks.parseAll(invalidUtf8).isEmpty())
    }

    @Test
    fun helpersDecodeSafely() {
        assertEquals("a+b c", GfVpnShareLinks.percentDecode("a+b%20c"))
        assertEquals("100%", GfVpnShareLinks.percentDecode("100%"))
        assertEquals("%zz", GfVpnShareLinks.percentDecode("%zz"))
        assertNull(GfVpnShareLinks.decodeBase64Text(""))
        assertEquals(emptyList<Int>(), GfVpnWireGuardLinks.parseReserved(" "))
        assertEquals(emptyList<Int>(), GfVpnWireGuardLinks.parseReserved(null))
        assertThrows(IllegalArgumentException::class.java) { GfVpnWireGuardLinks.parseReserved("1,2,300") }
        assertEquals("ab", GfVpnShareLinks.cleanName(" a\u0000b "))
    }

    @Test
    fun countriesFromNamesAndNodeIdentity() {
        assertEquals("NL", GfVpnCountries.fromName("[NL] Amsterdam"))
        assertEquals("GB", GfVpnCountries.fromName("UK London"))
        assertEquals("GB", GfVpnCountries.fromName("🇬🇧 London"))
        assertNull(GfVpnCountries.fromName("fast server"))
        assertNull(GfVpnCountries.fromName("XX ZZ"))
        assertNull(GfVpnCountries.normalize("XYZ"))
        val node = GfVpnNode(GfVpnProtocol.TROJAN, "", "Host.Example", 443, "pw")
        assertEquals("trojan://host.example:443#", node.key)
        assertEquals("Host.Example:443", node.label)
        assertEquals("FR", node.copy(countryCode = "FR").country)
        assertThrows(IllegalArgumentException::class.java) { GfVpnNode(GfVpnProtocol.TROJAN, "", " ", 1, "pw") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnNode(GfVpnProtocol.TROJAN, "", "h", 0, "pw") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnNode(GfVpnProtocol.TROJAN, "", "h", 1, "") }
    }
}
