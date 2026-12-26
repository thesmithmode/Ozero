package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

@ResourceLock(Resources.SYSTEM_PROPERTIES)
class WindowsDirectPolicyConfigTest {
    private val target = object : DesktopPolicyTunOutboundTarget {
        override val engineId = "singbox"
        override val upstreamHosts = listOf("example.org")
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24000
        override val parentHelperLeaseId: String? = null
        override val supportsIpv6 = false
        override fun outboundJson() = JSONObject().put("type", "socks").put("tag", "engine")
            .put("server", host).put("server_port", port)
    }

    @Test
    fun `protected Windows runtime transforms only admitted direct and directs its DNS through SOCKS`() {
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val policy = RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        "direct", "Direct", true, RoutingGroupAction.Direct,
                        RoutingGroupSources(domains = listOf("example.org")), dnsMode = RoutingDnsMode.DIRECT,
                    ),
                ),
                privateDirect = false,
            )
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.build(policy, target) }
            val canonical = SingboxPolicyTunConfig.build(policy, target, allowWindowsDirect = true)
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(canonical, target) }
            val parsed = SingboxPolicyTunConfig.parse(canonical, target, allowWindowsDirect = true)
            assertTrue(parsed.requiresWindowsDirect)
            val canonicalOutbounds = JSONObject(canonical).getJSONArray("outbounds")
            val directIndex = (0 until canonicalOutbounds.length())
                .single { canonicalOutbounds.getJSONObject(it).getString("tag") == "direct" }
            assertEquals(setOf("type", "tag"), canonicalOutbounds.getJSONObject(directIndex).keySet())
            for ((key, value) in listOf("type" to "socks", "server" to "127.0.0.1", "detour" to "engine")) {
                val invalid = JSONObject(canonical)
                invalid.getJSONArray("outbounds").getJSONObject(directIndex).put(key, value)
                assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.parse(invalid.toString(), target, allowWindowsDirect = true)
                }
            }
            val credentials = SocksCredentials("fixture-user", "fixture-password")
            assertThrows(IllegalArgumentException::class.java) { parsed.windowsHevSourceJson(22000, credentials) }
            val endpoint = WindowsDirectSocksEndpoint(22001, credentials)
            val transformed = JSONObject(parsed.windowsHevSourceJson(22000, credentials, endpoint))
            val direct = (0 until transformed.getJSONArray("outbounds").length())
                .map { transformed.getJSONArray("outbounds").getJSONObject(it) }
                .single { it.getString("tag") == "direct" }
            assertEquals(
                setOf("type", "tag", "server", "server_port", "version", "username", "password"), direct.keySet(),
            )
            assertEquals("socks", direct.getString("type"))
            assertEquals("127.0.0.1", direct.getString("server"))
            assertEquals(22001, direct.getInt("server_port"))
            val servers = transformed.getJSONObject("dns").getJSONArray("servers")
            val dns = (0 until servers.length()).map { servers.getJSONObject(it) }
                .single { it.getString("tag") == SingboxPolicyTunConfig.DIRECT_DNS_TAG }
            assertEquals("direct", dns.getString("detour"))
            val originalRules = JSONObject(canonical).getJSONObject("route").getJSONArray("rules")
            val rules = transformed.getJSONObject("route").getJSONArray("rules")
            val directRuleIndex = (0 until rules.length()).single {
                rules.getJSONObject(it).optString("outbound") == "direct"
            }
            val resolution = rules.getJSONObject(directRuleIndex - 1)
            assertEquals("resolve", resolution.getString("action"))
            assertEquals("example.org", resolution.getJSONArray("domain").getString(0))
            assertFalse(resolution.has("server"))
            val unchanged = (0 until rules.length()).filter { it != directRuleIndex - 1 }
                .map { rules.getJSONObject(it).toString() }
            assertEquals((0 until originalRules.length()).map { originalRules.getJSONObject(it).toString() }, unchanged)
            val unsafeRoute = JSONObject(canonical)
            val unsafeRules = unsafeRoute.getJSONObject("route").getJSONArray("rules")
            val unsafeDirect = (0 until unsafeRules.length()).map(unsafeRules::getJSONObject)
                .single { it.optString("outbound") == "direct" }
            unsafeDirect.put("server", "ozero-fakeip")
            val unsafe = SingboxPolicyTunConfig.parse(unsafeRoute.toString(), target, allowWindowsDirect = true)
            assertThrows(IllegalArgumentException::class.java) {
                unsafe.windowsHevSourceJson(22000, credentials, endpoint)
            }
            assertFalse(endpoint.toString().contains("fixture-password"))
            assertThrows(IllegalArgumentException::class.java) { WindowsDirectSocksEndpoint(0, credentials) }
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(transformed.toString(), target, allowWindowsDirect = true)
            }
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `Windows Direct resolution keeps earlier routes and uses existing global resolution`() {
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val block = RoutingGroup(
                "block", "Block", true, RoutingGroupAction.Block,
                RoutingGroupSources(domains = listOf("blocked.example")),
            )
            val direct = RoutingGroup(
                "direct", "Direct", true, RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("direct.example")), dnsMode = RoutingDnsMode.TUNNEL,
            )
            val credentials = SocksCredentials("fixture-user", "fixture-password")
            val endpoint = WindowsDirectSocksEndpoint(22001, credentials)
            fun rules(config: RoutingConfig): org.json.JSONArray {
                val source = SingboxPolicyTunConfig.build(config, target, allowWindowsDirect = true)
                val parsed = SingboxPolicyTunConfig.parse(source, target, allowWindowsDirect = true)
                return JSONObject(parsed.windowsHevSourceJson(22000, credentials, endpoint))
                    .getJSONObject("route").getJSONArray("rules")
            }
            val normal = rules(RoutingConfig(groups = listOf(block, direct), privateDirect = false))
            val blockIndex = (0 until normal.length()).single {
                normal.getJSONObject(it).optString("outbound") == "block"
            }
            val directIndex = (0 until normal.length()).single {
                normal.getJSONObject(it).optString("outbound") == "direct"
            }
            assertTrue(blockIndex < directIndex - 1)
            val resolve = normal.getJSONObject(directIndex - 1)
            assertEquals("resolve", resolve.getString("action"))
            assertEquals("direct.example", resolve.getJSONArray("domain").getString(0))
            assertFalse(resolve.has("server"))

            val ip = block.copy(sources = RoutingGroupSources(ipCidrs = listOf("203.0.113.0/24")))
            val globallyResolved = rules(RoutingConfig(groups = listOf(ip, direct), privateDirect = false))
            val resolutions = (0 until globallyResolved.length()).map { globallyResolved.getJSONObject(it) }
                .filter { it.optString("action") == "resolve" }
            assertEquals(1, resolutions.size)
            assertEquals(SingboxPolicyTunConfig.ENGINE_DNS_TAG, resolutions.single().getString("server"))
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `direct DNS alone requires a protected endpoint while ordinary policy does not`() {
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val ordinary = RoutingConfig(privateDirect = false)
            val ordinarySource = SingboxPolicyTunConfig.build(ordinary, target)
            val ordinaryConfig = SingboxPolicyTunConfig.parse(ordinarySource, target)
            assertFalse(ordinaryConfig.requiresWindowsDirect)
            val credentials = SocksCredentials("fixture-user", "fixture-password")
            ordinaryConfig.windowsHevSourceJson(22000, credentials)
            val directDns = ordinary.copy(
                groups = listOf(
                    RoutingGroup(
                        "dns", "DNS", true, RoutingGroupAction.Auto,
                        RoutingGroupSources(domains = listOf("example.org")), dnsMode = RoutingDnsMode.DIRECT,
                    ),
                ),
            )
            val source = SingboxPolicyTunConfig.build(directDns, target, allowWindowsDirect = true)
            val parsed = SingboxPolicyTunConfig.parse(source, target, allowWindowsDirect = true)
            assertTrue(parsed.requiresWindowsDirect)
            assertThrows(IllegalArgumentException::class.java) { parsed.windowsHevSourceJson(22000, credentials) }
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `nested outbound references cannot bypass endpoint admission`() {
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val source = JSONObject(SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target))
            val outbounds = source.getJSONArray("outbounds")
            val engine = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
                .single { it.getString("tag") == "engine" }
            engine.put("outbounds", org.json.JSONArray().put("direct"))
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(source.toString(), target)
            }
            val admitted = SingboxPolicyTunConfig.parse(source.toString(), target, allowWindowsDirect = true)
            assertTrue(admitted.requiresWindowsDirect)
            assertThrows(IllegalArgumentException::class.java) {
                admitted.windowsHevSourceJson(22000, SocksCredentials("user", "password"))
            }
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }
}
