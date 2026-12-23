package ru.ozero.app.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.singboxconfig.ConfigBuilder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidRoutingResolutionTest {
    private val files = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String = "/private/${entry.fileName}"
        override fun remotePath(remote: RemoteRuleSet): String? = null
    }

    private fun config(policy: RoutingConfig, ipv6: Boolean, proxy: Boolean): JSONObject {
        val original = ConfigBuilder.buildLocalSocksBridgeConfig(
            socksPort = 1081,
            listenPort = if (proxy) 1080 else null,
            dnsServers = listOf("https://dns.example/dns-query"),
            ipv6Enabled = ipv6,
        )
        return JSONObject(applyAndroidRouting(original, policy, files, ipv6, proxy))
    }

    private fun rules(root: JSONObject): List<JSONObject> = root.getJSONObject("route").getJSONArray("rules").items()

    @Test
    fun `domain rules precede resolution and GeoIP receives real addresses`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "domain", "Domain", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
                RoutingGroup(
                    "ip", "IP", true, RoutingGroupAction.Block,
                    RoutingGroupSources(ruleSets = listOf("geoip:telegram")),
                ),
            ),
            privateDirect = false,
        )
        for (proxy in listOf(false, true)) {
            val root = config(policy, ipv6 = false, proxy = proxy)
            val rules = rules(root)
            val domain = rules.indexOfFirst { it.has("domain") }
            val resolve = rules.indexOfFirst { it.optString("action") == "resolve" }
            val geo = rules.indexOfFirst { it.has("rule_set") }
            val ipv6Block = rules.indexOfFirst { it.optJSONArray("ip_cidr")?.optString(0) == "::/0" }
            assertTrue(ipv6Block >= 0 && ipv6Block < domain && domain < resolve && resolve < geo)
            assertEquals("ipv4_only", rules[resolve].getString("strategy"))
            assertEquals("ozero-tunnel-dns", rules[resolve].getString("server"))
            assertEquals("reject", rules[geo].getString("action"))
            val entry = root.getJSONObject("route").getJSONArray("rule_set").getJSONObject(0)
            assertEquals("rs-geoip-telegram", entry.getString("tag"))
            assertEquals("/private/geoip-telegram.srs", entry.getString("path"))
            assertEquals("sniff", rules.first().getString("action"))
        }
    }

    @Test
    fun `private network rules resolve fake addresses while domain only policies do not`() {
        val privateRules = rules(config(RoutingConfig(), ipv6 = true, proxy = false))
        val resolve = privateRules.indexOfFirst { it.optString("action") == "resolve" }
        val privateRule = privateRules.indexOfFirst { it.has("ip_is_private") }
        assertTrue(resolve >= 0 && privateRule == resolve + 1)
        assertFalse(privateRules[resolve].has("strategy"))
        assertFalse(privateRules.any { it.optJSONArray("ip_cidr")?.optString(0) == "::/0" })
        val domainOnly = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "domain", "Domain", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
            privateDirect = false,
        )
        assertFalse(rules(config(domainOnly, ipv6 = true, proxy = true)).any { it.optString("action") == "resolve" })
    }

    @Test
    fun `HTTP and TLS selectors follow sniffing before IP resolution`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "protocol", "Protocols", true, RoutingGroupAction.Block,
                    RoutingGroupSources(protocols = listOf("http", "tls")),
                ),
            ),
        )
        val rules = rules(config(policy, ipv6 = true, proxy = false))
        val protocol = rules.indexOfFirst { it.has("protocol") && it.optString("action") == "reject" }
        val resolve = rules.indexOfFirst { it.optString("action") == "resolve" }
        assertEquals("sniff", rules.first().getString("action"))
        assertTrue(protocol > 0 && resolve > protocol)
        assertEquals("http", rules[protocol].getJSONArray("protocol").getString(0))
        assertEquals("tls", rules[protocol].getJSONArray("protocol").getString(1))
    }

    @Test
    fun `missing engine DNS uses a protected numeric fallback`() {
        val original = ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList())
        val root = JSONObject(applyAndroidRouting(original, RoutingConfig(), files, ipv6Enabled = true))
        val tunnel = root.getJSONObject("dns").getJSONArray("servers").items()
            .single { it.optString("tag") == "ozero-tunnel-dns" }
        assertEquals("9.9.9.9", tunnel.getString("server"))
        assertEquals("proxy", tunnel.getString("detour"))
    }

    @Test
    fun `engine DNS uses protected bootstrap and custom provider uses numeric TLS endpoint`() {
        val root = config(RoutingConfig(privateDirect = false), ipv6 = false, proxy = false)
        val dns = root.getJSONObject("dns")
        val servers = dns.getJSONArray("servers").items()
        val tunnel = servers.single { it.optString("tag") == "ozero-tunnel-dns" }
        assertEquals("proxy", tunnel.getString("detour"))
        assertEquals("ozero-bootstrap-dns", tunnel.getString("domain_resolver"))
        val bootstrap = servers.single { it.optString("tag") == "ozero-bootstrap-dns" }
        assertEquals("proxy", bootstrap.getString("detour"))
        assertEquals("9.9.9.9", bootstrap.getString("server"))
        assertEquals("AAAA", dns.getJSONArray("rules").getJSONObject(0).getString("query_type"))
        val fake = servers.single { it.optString("type") == "fakeip" }
        assertFalse(fake.has("inet6_range"))

        val custom = config(RoutingConfig(dnsProvider = DnsProvider.CLOUDFLARE), ipv6 = true, proxy = false)
        val selected = custom.getJSONObject("dns").getJSONArray("servers").items()
            .single { it.optString("tag") == "ozero-tunnel-dns" }
        assertEquals("1.1.1.1", selected.getString("server"))
        assertEquals("cloudflare-dns.com", selected.getJSONObject("tls").getString("server_name"))
        assertEquals("proxy", selected.getString("detour"))
        assertTrue(custom.getJSONObject("dns").getJSONArray("servers").items().any { it.has("inet6_range") })
    }

    @Test
    fun `earlier IP rules prevent later domains from selecting direct DNS`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "ip", "IP", true, RoutingGroupAction.Block,
                    RoutingGroupSources(ipCidrs = listOf("192.0.2.0/24")),
                ),
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
            finalAction = RoutingGroupAction.Direct,
            privateDirect = false,
        )
        val dns = config(policy, ipv6 = true, proxy = false).getJSONObject("dns")
        assertFalse(dns.getJSONArray("servers").items().any { it.optString("tag") == "ozero-direct-dns" })
        assertFalse(dns.getJSONArray("rules").items().any { it.optString("server") == "ozero-direct-dns" })
    }

    @Test
    fun `direct domains retain the selected resolver when earlier groups are decidable`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
            dnsProvider = DnsProvider.CLOUDFLARE,
            privateDirect = false,
        )
        val root = config(policy, ipv6 = true, proxy = true)
        val dns = root.getJSONObject("dns")
        val direct = dns.getJSONArray("servers").items().single { it.optString("tag") == "ozero-direct-dns" }
        assertEquals("1.1.1.1", direct.getString("server"))
        assertFalse(direct.has("detour"))
        assertTrue(dns.getJSONArray("rules").items().any { it.optString("server") == "ozero-direct-dns" })
        val outbound = root.getJSONArray("outbounds").items().single { it.optString("tag") == "direct" }
        assertEquals("ozero-direct-dns", outbound.getString("domain_resolver"))
    }

    @Test
    fun `package groups reject unknown identities before evaluating user rules`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "apps", "Apps", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(processNames = listOf("org.example.app")),
                ),
            ),
            privateDirect = false,
        )
        val root = config(policy, ipv6 = true, proxy = false)
        val route = root.getJSONObject("route")
        val rules = rules(root)
        val unknown = rules.indexOfFirst { it.has("package_name") && it.optString("action") == "reject" }
        val app = rules.indexOfFirst { it.optJSONArray("package_name")?.optString(0) == "org.example.app" }
        assertTrue(route.getBoolean("find_process"))
        assertTrue(unknown >= 0 && app > unknown)
        assertEquals("direct", rules[app].getString("outbound"))
        assertFalse(
            root.getJSONObject("dns").getJSONArray("servers").items()
                .any { it.optString("tag") == "ozero-direct-dns" },
        )
    }

    @Test
    fun `mixed AND group cannot select direct DNS from its domain alone`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "mixed", "Mixed", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("example.org"), ipCidrs = listOf("192.0.2.0/24")),
                    dnsMode = RoutingDnsMode.DIRECT,
                    matchAll = true,
                ),
                RoutingGroup(
                    "later", "Later", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("later.example")),
                ),
            ),
            finalAction = RoutingGroupAction.Direct,
            privateDirect = false,
        )
        val root = config(policy, ipv6 = true, proxy = false)
        val rules = rules(root)
        val mixed = rules.single { it.optString("type") == "logical" }
        assertEquals("and", mixed.getString("mode"))
        assertEquals(2, mixed.getJSONArray("rules").length())
        assertEquals("direct", mixed.getString("outbound"))
        assertEquals(1, rules.count { it.optString("action") == "resolve" })
        val dns = root.getJSONObject("dns")
        assertFalse(dns.getJSONArray("servers").items().any { it.optString("tag") == "ozero-direct-dns" })
        assertFalse(dns.getJSONArray("rules").items().any { it.optString("server") == "ozero-direct-dns" })
    }

    @Test
    fun `remote IP sets resolve once before matching and disabled groups do not load`() {
        val ip = RemoteRuleSet("ip", "https://example.org/ip.srs", RuleSetKind.IP)
        val disabled = RemoteRuleSet("disabled", "https://example.org/disabled.srs", RuleSetKind.DOMAIN)
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "disabled", "Disabled", false, RoutingGroupAction.Block,
                    RoutingGroupSources(remoteRuleSets = listOf(disabled)),
                ),
                RoutingGroup(
                    "ip", "IP", true, RoutingGroupAction.Block,
                    RoutingGroupSources(remoteRuleSets = listOf(ip), ipCidrs = listOf("192.0.2.0/24")),
                ),
            ),
            privateDirect = false,
        )
        val available = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String? = null
            override fun remotePath(remote: RemoteRuleSet): String? =
                if (remote == ip) "/private/ip.srs" else error("Disabled set was requested")
        }
        val input = ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList())
        val root = JSONObject(applyAndroidRouting(input, policy, available, ipv6Enabled = true))
        val rules = rules(root)
        val resolve = rules.indexOfFirst { it.optString("action") == "resolve" }
        val set = rules.indexOfFirst { it.has("rule_set") }
        assertTrue(resolve >= 0 && set > resolve)
        assertEquals(1, rules.count { it.optString("action") == "resolve" })
        val sets = root.getJSONObject("route").getJSONArray("rule_set")
        assertEquals(1, sets.length())
        assertEquals(ip.tag, sets.getJSONObject(0).getString("tag"))
    }

    @Test
    fun `only IP rule sets trigger address resolution for catalog and remote sources`() {
        val remoteDomain = RemoteRuleSet("domain", "https://example.org/domain.srs", RuleSetKind.DOMAIN)
        val remoteIp = RemoteRuleSet("ip", "https://example.org/ip.srs", RuleSetKind.IP)
        val available = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String = "/private/${entry.fileName}"
            override fun remotePath(remote: RemoteRuleSet): String = "/private/${remote.id}.srs"
        }
        val cases = listOf(
            RoutingGroupSources(ruleSets = listOf("geosite:google")) to false,
            RoutingGroupSources(ruleSets = listOf("geoip:telegram")) to true,
            RoutingGroupSources(remoteRuleSets = listOf(remoteDomain)) to false,
            RoutingGroupSources(remoteRuleSets = listOf(remoteIp)) to true,
        )
        val original = ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList())
        for ((sources, expectResolve) in cases) {
            val policy = RoutingConfig(
                groups = listOf(RoutingGroup("set", "Set", true, RoutingGroupAction.Block, sources)),
                privateDirect = false,
            )
            val root = JSONObject(applyAndroidRouting(original, policy, available, ipv6Enabled = true))
            val rules = rules(root)
            val resolve = rules.indexOfFirst { it.optString("action") == "resolve" }
            val ruleSet = rules.indexOfFirst { it.has("rule_set") }
            assertTrue(ruleSet >= 0)
            if (expectResolve) {
                assertTrue(resolve >= 0 && resolve < ruleSet)
            } else {
                assertEquals(-1, resolve)
            }
        }
    }

    @Test
    fun `engine direct DNS preserves the engine server without its tunnel detour`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domainSuffixes = listOf("example.org")),
                ),
            ),
            privateDirect = false,
        )
        val root = config(policy, ipv6 = true, proxy = false)
        val dns = root.getJSONObject("dns")
        val servers = dns.getJSONArray("servers").items()
        val tunnel = servers.single { it.optString("tag") == "ozero-tunnel-dns" }
        val direct = servers.single { it.optString("tag") == "ozero-direct-dns" }
        assertEquals("proxy", tunnel.getString("detour"))
        assertEquals(tunnel.getString("server"), direct.getString("server"))
        assertEquals(tunnel.getString("domain_resolver"), direct.getString("domain_resolver"))
        assertFalse(direct.has("detour"))
        assertTrue(dns.getBoolean("reverse_mapping"))
        assertEquals("ozero-tunnel-dns", dns.getString("final"))
    }

    @Test
    fun `explicit tunnel DNS overrides a direct group and direct final remains available`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("example.org")),
                    dnsMode = RoutingDnsMode.TUNNEL,
                ),
            ),
            finalAction = RoutingGroupAction.Direct,
            dnsProvider = DnsProvider.GOOGLE,
            privateDirect = false,
        )
        val dns = config(policy, ipv6 = false, proxy = true).getJSONObject("dns")
        assertTrue(dns.getBoolean("reverse_mapping"))
        val rules = dns.getJSONArray("rules").items()
        val domain = rules.single { it.has("domain") }
        assertEquals("ozero-tunnel-dns", domain.getString("server"))
        assertEquals("ozero-direct-dns", rules.last().getString("server"))
        val direct = dns.getJSONArray("servers").items().single { it.optString("tag") == "ozero-direct-dns" }
        assertEquals("8.8.8.8", direct.getString("server"))
        assertEquals("dns.google", direct.getJSONObject("tls").getString("server_name"))
        assertFalse(direct.has("detour"))
    }

    @Test
    fun `only proxy servers receive physical bootstrap with the requested IP family`() {
        for (ipv6 in listOf(false, true)) {
            val original = JSONObject(
                ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList()),
            )
            val outbounds = original.getJSONArray("outbounds")
            val direct = outbounds.items().single { it.optString("tag") == "direct" }
            direct.put("server", "unused.example")
            val root = JSONObject(
                applyAndroidRouting(original.toString(), RoutingConfig(privateDirect = false), files, ipv6),
            )
            val result = root.getJSONArray("outbounds").items()
            assertFalse(result.single { it.optString("tag") == "direct" }.has("domain_resolver"))
            val proxy = result.single { it.optString("tag") == "proxy" }
            if (ipv6) {
                assertEquals("dns-local", proxy.getString("domain_resolver"))
            } else {
                val resolver = proxy.getJSONObject("domain_resolver")
                assertEquals("dns-local", resolver.getString("server"))
                assertEquals("ipv4_only", resolver.getString("strategy"))
            }
        }
    }

    @Test
    fun `engine DNS without proxy detour uses protected fallback`() {
        val original = JSONObject(ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList()))
        val dns = original.getJSONObject("dns")
        dns.put("servers", JSONArray().put(JSONObject().put("tag", "local").put("server", "192.0.2.1")))
        dns.put("final", "local")
        val root = JSONObject(applyAndroidRouting(original.toString(), RoutingConfig(), files, ipv6Enabled = true))
        val tunnel = root.getJSONObject("dns").getJSONArray("servers").items()
            .single { it.optString("tag") == "ozero-tunnel-dns" }
        assertEquals("9.9.9.9", tunnel.getString("server"))
        assertEquals("proxy", tunnel.getString("detour"))
    }

    @Test
    fun `numeric engine DNS stays protected without adding a bootstrap server`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
            privateDirect = false,
        )
        for (ipv6 in listOf(false, true)) {
            val original = JSONObject(
                ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList()),
            )
            val dns = original.getJSONObject("dns")
            val upstream = JSONObject()
                .put("tag", "engine-dns")
                .put("type", "udp")
                .put("server", "192.0.2.53")
                .put("detour", "proxy")
            dns.put("servers", JSONArray().put(upstream)).put("final", "engine-dns")

            val root = JSONObject(applyAndroidRouting(original.toString(), policy, files, ipv6))
            val result = root.getJSONObject("dns")
            val servers = result.getJSONArray("servers").items()
            val tunnel = servers.single { it.optString("tag") == "ozero-tunnel-dns" }
            val direct = servers.single { it.optString("tag") == "ozero-direct-dns" }
            assertEquals("192.0.2.53", tunnel.getString("server"))
            assertEquals("proxy", tunnel.getString("detour"))
            assertFalse(tunnel.has("domain_resolver"))
            assertFalse(servers.any { it.optString("tag") == "ozero-bootstrap-dns" })
            assertEquals("192.0.2.53", direct.getString("server"))
            assertFalse(direct.has("detour"))
            assertFalse(direct.has("domain_resolver"))
            assertEquals(!ipv6, result.has("strategy"))
            assertEquals(
                "ozero-direct-dns",
                root.getJSONArray("outbounds").items().single { it.optString("tag") == "direct" }
                    .getString("domain_resolver"),
            )
        }
    }

    @Test
    fun `unprotected engine DNS is never reused for direct domain resolution`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("example.org")),
                ),
            ),
            privateDirect = false,
        )
        val original = JSONObject(ConfigBuilder.buildLocalSocksBridgeConfig(socksPort = 1081, dnsServers = emptyList()))
        original.getJSONObject("dns").apply {
            val otherTunnel = JSONObject().put("tag", "other").put("detour", "proxy").put("server", "192.0.2.54")
            val local = JSONObject().put("tag", "local").put("server", "192.0.2.53")
            put("servers", JSONArray().put(otherTunnel).put(local))
            put("final", "local")
        }
        val root = JSONObject(applyAndroidRouting(original.toString(), policy, files, ipv6Enabled = true))
        val servers = root.getJSONObject("dns").getJSONArray("servers").items()
        val tunnel = servers.single { it.optString("tag") == "ozero-tunnel-dns" }
        val direct = servers.single { it.optString("tag") == "ozero-direct-dns" }
        assertEquals("9.9.9.9", tunnel.getString("server"))
        assertEquals("proxy", tunnel.getString("detour"))
        assertEquals("9.9.9.9", direct.getString("server"))
        assertFalse(direct.has("detour"))
        val rules = root.getJSONObject("dns").getJSONArray("rules").items()
        assertTrue(rules.any { it.optString("server") == "ozero-direct-dns" })
    }

    private fun JSONArray.items(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
}
