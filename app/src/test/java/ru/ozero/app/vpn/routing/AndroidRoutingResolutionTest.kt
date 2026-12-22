package ru.ozero.app.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingRuleSetFiles
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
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

    private fun JSONArray.items(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
}
