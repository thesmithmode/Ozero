package ru.ozero.desktop.engines.gfvpn

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.vpn.core.SocksCredentials

class GfVpnRuntimeConfigsTest {
    @TempDir
    lateinit var tempDir: Path

    private val creds = SocksCredentials("ozero", "secret")
    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val wgPriv = "aHR0cHM6Ly93d3cueW91dHViZS5jb20vd2F0Y2g/dj1="
    private val wgPub = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

    private val xrayLinks = listOf(
        "vless://$uuid@203.0.113.10:443?encryption=none&flow=xtls-rprx-vision&security=reality&sni=www.microsoft.com" +
            "&pbk=Z84J2IelR9ch3k8VtlVhhs5ycBUlXA7wHBWcBrjqnAw&sid=6ba85179e30d4fc2&type=tcp#reality",
        "vless://$uuid@cdn.example:443?type=ws&security=tls&path=%2Fws&host=cdn.example&fp=chrome&alpn=h2#ws",
        "vless://$uuid@cdn.example:443?type=xhttp&security=tls&path=%2Fx&mode=packet-up#xhttp",
        "vless://$uuid@cdn.example:443?type=httpupgrade&security=tls&path=%2Fu#hu",
        "vless://$uuid@10.0.0.5:80?type=tcp&headerType=http&path=%2Fh&host=h.example#http-header",
        "vless://$uuid@10.0.0.5:80?type=tcp&headerType=http#http-default",
        "trojan://pw@t.example:443?type=grpc&serviceName=svc&mode=multi&pcs=" + "ab".repeat(32) + "&vcn=t.example#grpc",
        "vless://$uuid@cdn.example:443?type=grpc&serviceName=svc&authority=rpc.example&security=tls#grpc",
        "vmess://$uuid@v.example:443?type=ws&security=tls#vmess",
    )

    @Test
    fun xhttpRejectsInlineOptionsInsteadOfIgnoringThem() {
        listOf("xPaddingBytes=100-200", "noSSEHeader=true", "sessionKey=test", "noSSEHeader").forEach { field ->
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnShareLinks.parse("trojan://pw@x.example:443?type=xhttp&$field")
            }
        }
        val json = JSONObject().put("add", "v.example").put("id", uuid).put("port", 443)
            .put("net", "xhttp").put("xPaddingBytes", "100-200")
        val link = "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toString().toByteArray())
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse(link) }
    }

    @Test
    fun vmessXhttpRejectsLenientExtraObjectSyntax() {
        val json = """{"add":"v.example","id":"$uuid","port":443,"net":"xhttp",
            "extra":{'noSSEHeader':true}}"""
        val link = "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toByteArray())
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse(link) }
    }

    @Test
    fun vlessXhttpPreservesValidatedSettingsAndRejectsBadExtras() {
        val base = "vless://$uuid@cdn.example:443?type=xhttp&security=tls"
        val link = base + "&mode=packet-up&extra=%7B%22noGRPCHeader%22%3Atrue%7D"
        val config = JSONObject(GfVpnRuntimeConfigs.xray(GfVpnShareLinks.parse(link), 1, creds))
        val settings = config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
            .getJSONObject("xhttpSettings")
        assertEquals("packet-up", settings.getString("mode"))
        assertTrue(settings.getBoolean("noGRPCHeader"))
        assertFalse(settings.has("extra"))
        listOf("%7Bbroken%7D", "%7B%22downloadSettings%22%3A%7B%7D%7D").forEach { extra ->
            assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("$base&extra=$extra") }
        }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("$base&mode=bad") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("$base&mode=auto&mode=packet-up") }
        assertThrows(IllegalArgumentException::class.java) { GfVpnShareLinks.parse("$base&extra") }
    }

    @Test
    fun trojanAndVmessXhttpNeverDiscardExtra() {
        val extra = "%7B%22noGRPCHeader%22%3Atrue%7D"
        val links = listOf(
            "trojan://pw@t.example:443?type=xhttp&mode=packet-up&extra=$extra",
            "vmess://$uuid@v.example:443?type=xhttp&mode=packet-up&extra=$extra",
        )
        links.forEach { link ->
            val config = JSONObject(GfVpnRuntimeConfigs.xray(GfVpnShareLinks.parse(link), 1, creds))
            val xhttp = config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
                .getJSONObject("xhttpSettings")
            assertEquals("packet-up", xhttp.getString("mode"))
            assertTrue(xhttp.getBoolean("noGRPCHeader"))
            assertThrows(IllegalArgumentException::class.java) {
                GfVpnShareLinks.parse(link.replace(extra, "%7B%22downloadSettings%22%3A%7B%7D%7D"))
            }
        }
        val json = JSONObject().put("add", "v.example").put("id", uuid).put("port", 443)
            .put("net", "xhttp").put("mode", "stream-up").put("extra", JSONObject().put("noSSEHeader", true))
        val link = "vmess://" + java.util.Base64.getEncoder().encodeToString(json.toString().toByteArray())
        val config = JSONObject(GfVpnRuntimeConfigs.xray(GfVpnShareLinks.parse(link), 1, creds))
        val xhttp = config.getJSONArray("outbounds").getJSONObject(0).getJSONObject("streamSettings")
            .getJSONObject("xhttpSettings")
        assertEquals("stream-up", xhttp.getString("mode"))
        assertTrue(xhttp.getBoolean("noSSEHeader"))
        val unsupported = links[0].replace(extra, "%7B%22downloadSettings%22%3A%7B%7D%7D")
        val stored = GfVpnShareLinks.parseStorageLink(unsupported)
        assertThrows(IllegalArgumentException::class.java) { GfVpnRuntimeConfigs.xray(stored, 1, creds) }
    }

    @Test
    fun xrayConfigsExposeOnlyAuthenticatedLoopbackSocks() {
        xrayLinks.map(GfVpnShareLinks::parse).forEach { node ->
            val json = JSONObject(GfVpnRuntimeConfigs.build(node, 10_800, creds))
            val inbound = json.getJSONArray("inbounds").getJSONObject(0)
            assertEquals("127.0.0.1", inbound.getString("listen"))
            assertEquals("password", inbound.getJSONObject("settings").getString("auth"))
            val outbound = json.getJSONArray("outbounds").getJSONObject(0)
            assertEquals(node.protocol.scheme, outbound.getString("protocol"))
        }
        val reality = JSONObject(GfVpnRuntimeConfigs.xray(GfVpnShareLinks.parse(xrayLinks[0]), 1, creds))
            .getJSONArray("outbounds").getJSONObject(0)
        val realitySettings = reality.getJSONObject("streamSettings").getJSONObject("realitySettings")
        assertEquals("chrome", realitySettings.getString("fingerprint"))
        assertEquals("6ba85179e30d4fc2", realitySettings.getString("shortId"))
        val user = reality.getJSONObject("settings").getJSONArray("vnext").getJSONObject(0)
            .getJSONArray("users").getJSONObject(0)
        assertEquals("xtls-rprx-vision", user.getString("flow"))
        val insecure = GfVpnShareLinks.parse("trojan://pw@t.example:443?allowInsecure=1")
        val tls = JSONObject(GfVpnRuntimeConfigs.xray(insecure, 1, creds)).getJSONArray("outbounds").getJSONObject(0)
            .getJSONObject("streamSettings").getJSONObject("tlsSettings")
        assertFalse(tls.has("allowInsecure"))
        assertEquals("t.example", tls.getString("serverName"))
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnRuntimeConfigs.xray(GfVpnShareLinks.parse("hy2://a@h.example:443"), 1, creds)
        }
    }

    @Test
    fun trojanTlsKeepsTheSelectedEndpointAndVerifiedServerName() {
        val node = GfVpnShareLinks.parse(
            "trojan://fixture-password@origin.fixture.test:1085?security=tls&sni=tls.fixture.test#Fixture",
        )
        val outbound = JSONObject(GfVpnRuntimeConfigs.build(node, 1080, creds))
            .getJSONArray("outbounds").getJSONObject(0)
        assertEquals("trojan", outbound.getString("protocol"))
        val server = outbound.getJSONObject("settings").getJSONArray("servers").getJSONObject(0)
        assertEquals("origin.fixture.test", server.getString("address"))
        assertEquals(1085, server.getInt("port"))
        assertEquals("fixture-password", server.getString("password"))
        val stream = outbound.getJSONObject("streamSettings")
        assertEquals("tcp", stream.getString("network"))
        assertEquals("tls", stream.getString("security"))
        val tls = stream.getJSONObject("tlsSettings")
        assertEquals("tls.fixture.test", tls.getString("serverName"))
        assertFalse(tls.has("allowInsecure"))
    }

    @Test
    fun hysteriaFixtureUsesAuthenticatedTlsWithAnExplicitServerName() {
        val node = GfVpnShareLinks.parse(
            "hy2://fixture-password@origin.fixture.test:1086?sni=tls.fixture.test#Fixture",
        )
        val config = JSONObject(GfVpnRuntimeConfigs.build(node, 1080, creds))
        assertEquals("origin.fixture.test:1086", config.getString("server"))
        assertEquals("fixture-password", config.getString("auth"))
        val tls = config.getJSONObject("tls")
        assertEquals("tls.fixture.test", tls.getString("sni"))
        assertFalse(tls.getBoolean("insecure"))
        assertFalse(tls.has("pinSHA256"))
    }

    @Test
    fun generatedXrayConfigsPassRealXrayValidation() {
        val xray = binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is staged only on Linux x64")
        xrayLinks.map(GfVpnShareLinks::parse).forEachIndexed { index, node ->
            val file = tempDir.resolve("x$index.json")
            Files.writeString(file, GfVpnRuntimeConfigs.build(node, 10_800 + index, creds))
            val (code, output) = run(listOf(xray.toString(), "run", "-test", "-c", file.toString()))
            assertEquals(0, code, node.name + ": " + output)
            assertTrue(output.contains("Configuration OK"), output)
        }
    }

    @Test
    fun hysteriaConfigCarriesTlsObfsAndAuth() {
        val node = GfVpnShareLinks.parse(
            "hy2://auth@[2001:db8::2]:443,1000-2000?sni=s.example&insecure=1&obfs=salamander&obfs-password=o&pinSHA256=AA",
        )
        val json = JSONObject(GfVpnRuntimeConfigs.build(node, 1081, creds))
        assertEquals("[2001:db8::2]:443,1000-2000", json.getString("server"))
        assertEquals("auth", json.getString("auth"))
        assertTrue(json.getJSONObject("tls").getBoolean("insecure"))
        assertEquals("AA", json.getJSONObject("tls").getString("pinSHA256"))
        assertEquals("o", json.getJSONObject("obfs").getJSONObject("salamander").getString("password"))
        assertEquals("127.0.0.1:1081", json.getJSONObject("socks5").getString("listen"))
        val plain = JSONObject(GfVpnRuntimeConfigs.hysteria(GfVpnShareLinks.parse("hy2://a@h.example:443"), 1, creds))
        assertFalse(plain.has("obfs"))
        assertEquals("h.example", plain.getJSONObject("tls").getString("sni"))
        assertFalse(plain.getJSONObject("tls").has("pinSHA256"))
        assertFalse(plain.getJSONObject("tls").getBoolean("insecure"))
        val pinned = GfVpnShareLinks.parse("hy2://a@h.example:443?pinSHA256=AB")
        val pinnedTls = JSONObject(GfVpnRuntimeConfigs.hysteria(pinned, 1, creds)).getJSONObject("tls")
        assertTrue(pinnedTls.getBoolean("insecure"))
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnRuntimeConfigs.hysteria(GfVpnShareLinks.parse(xrayLinks[1]), 1, creds)
        }
    }

    @Test
    fun wireGuardConfigUsesSingboxEndpointAndPassesRealSingboxCheck() {
        val node = GfVpnShareLinks.parse(
            "wg://engage.cloudflareclient.com:2408?pk=$wgPriv&peer_pk=" + wgPub.replace("+", "%2B") +
                "&local_address=172.16.0.2/32&reserved=1,2,3&mtu=1420",
        )
        val json = JSONObject(GfVpnRuntimeConfigs.build(node, 1082, creds))
        val endpoint = json.getJSONArray("endpoints").getJSONObject(0)
        assertEquals("wireguard", endpoint.getString("type"))
        assertEquals(1420, endpoint.getInt("mtu"))
        assertEquals(3, endpoint.getJSONArray("peers").getJSONObject(0).getJSONArray("reserved").length())
        val noReserved = node.copy(reserved = emptyList(), mtu = 0)
        val defaultEndpoint = JSONObject(GfVpnRuntimeConfigs.singbox(noReserved, 1, creds))
            .getJSONArray("endpoints").getJSONObject(0)
        assertEquals(1280, defaultEndpoint.getInt("mtu"))
        assertFalse(defaultEndpoint.getJSONArray("peers").getJSONObject(0).has("reserved"))
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnRuntimeConfigs.singbox(GfVpnShareLinks.parse(xrayLinks[1]), 1, creds)
        }
        val singbox = binary("ozero.gfvpn.singbox", "../../singbox/linux-x86_64/sing-box")
        assumeTrue(singbox != null, "sing-box runtime is staged only on Linux x64")
        val file = tempDir.resolve("wg.json")
        Files.writeString(file, json.toString())
        val (code, output) = run(listOf(singbox.toString(), "check", "-c", file.toString()))
        assertEquals(0, code, output)
    }

    @Test
    fun commandsMatchEachRuntime() {
        assertEquals(listOf("x", "run", "-c", "c"), GfVpnRuntimeConfigs.command(GfVpnRuntimeKind.XRAY, "x", "c"))
        assertEquals(
            listOf("h", "client", "-c", "c", "--disable-update-check"),
            GfVpnRuntimeConfigs.command(GfVpnRuntimeKind.HYSTERIA, "h", "c"),
        )
        assertEquals(
            listOf("s", "run", "-c", "c", "--disable-color"),
            GfVpnRuntimeConfigs.command(GfVpnRuntimeKind.SINGBOX, "s", "c"),
        )
    }

    private fun run(command: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor(30, TimeUnit.SECONDS))
        return process.exitValue() to output
    }

    companion object {
        /** Resolves a staged runtime from a system property or the gitignored desktop resource folder. */
        fun binary(property: String, resource: String): Path? {
            if (!System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) return null
            val candidates = listOfNotNull(
                System.getProperty(property),
                "src/main/resources/native/gfvpn/linux-x86_64/$resource",
            )
            return candidates.map { Paths.get(it).toAbsolutePath().normalize() }.firstOrNull(Files::isExecutable)
        }
    }
}
