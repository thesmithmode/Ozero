package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxDesktopIpv4ConfigTest {
    @Test
    fun `IPv4 runtime restricts DNS and destinations without changing imported profile`() {
        val source = profileJson()
        val profile = SingboxDesktopProfile.parse(source)
        assertEquals(source, profile.runtimeJson(true))
        val config = JSONObject(profile.runtimeJson(false))
        val dns = config.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        val dnsRules = dns.getJSONArray("rules")
        assertEquals("AAAA", dnsRules.getJSONObject(0).getJSONArray("query_type").getString(0))
        val nestedRule = dnsRules.getJSONObject(1).getJSONArray("rules").getJSONObject(0)
        assertFalse(nestedRule.has("strategy"))
        val route = config.getJSONObject("route")
        assertEquals("ipv4_only", route.getJSONObject("default_domain_resolver").getString("strategy"))
        assertEquals("::/0", route.getJSONArray("rules").getJSONObject(0).getJSONArray("ip_cidr").getString(0))
        assertEquals("reject", route.getJSONArray("rules").getJSONObject(0).getString("action"))
        assertEquals("ipv4_only", route.getJSONArray("rules").getJSONObject(1).getString("strategy"))
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("bootstrap", outbound.getJSONObject("domain_resolver").getString("server"))
        assertEquals("ipv4_only", outbound.getJSONObject("domain_resolver").getString("strategy"))
        assertFalse(outbound.has("inet6_bind_address"))
        assertEquals(source, profile.sourceJson)
    }

    @Test
    fun `native case aliases cannot override IPv4 only rejection or DNS rewriting`() {
        val mutations: List<(JSONObject) -> Unit> = listOf(
            { it.getJSONObject("route").put("Rules", JSONArray()) },
            { it.getJSONObject("dns").put("Strategy", "prefer_ipv6") },
            { it.getJSONObject("dns").getJSONArray("rules").getJSONObject(0).put("RULES", JSONArray()) },
            { it.getJSONObject("dns").getJSONArray("servers").getJSONObject(0).put("SERVER", "2001:db8::1") },
            { it.getJSONArray("outbounds").getJSONObject(0).put("INET6_BIND_ADDRESS", "::1") },
            {
                it.getJSONArray("outbounds").getJSONObject(0).put(
                    "domain_resolver",
                    JSONObject().put("server", "bootstrap").put("Strategy", "ipv6_only"),
                )
            },
            { it.getJSONObject("route").getJSONArray("rules").getJSONObject(0).put("ACTION", "route") },
        )
        for (mutate in mutations) {
            val source = JSONObject(profileJson()).apply(mutate).toString()
            val profile = SingboxDesktopProfile.parse(source)
            assertEquals(source, profile.runtimeJson(true))
            assertThrows(IllegalArgumentException::class.java) { profile.runtimeJson(false) }
            assertEquals(source, profile.sourceJson)
        }
    }

    @Test
    fun `IPv6 upstream is rejected only for IPv4 runtime`() {
        for (source in listOf(profileJson(server = "2001:db8::1"), profileJson(dnsServer = "2001:db8::2"))) {
            val profile = SingboxDesktopProfile.parse(source)
            assertEquals(source, profile.runtimeJson(true))
            assertThrows(IllegalArgumentException::class.java) { profile.runtimeJson(false) }
            assertEquals(source, profile.sourceJson)
        }
    }

    @Test
    fun `WireGuard prefixes are lists of local addresses and peers are network endpoints`() {
        val source = JSONObject(profileJson()).apply {
            val endpoint = JSONObject(
                """
                    {"type":"wireguard","address":["10.0.0.2/32","fd00::2/128"],
                     "peers":[{"address":"peer.example","port":51820,
                               "allowed_ips":["0.0.0.0/0","::/0"]}]}
                """.trimIndent(),
            )
            put("endpoints", JSONArray().put(endpoint))
        }.toString()
        val profile = SingboxDesktopProfile.parse(source)
        val endpoint = JSONObject(profile.runtimeJson(false)).getJSONArray("endpoints").getJSONObject(0)
        assertEquals("10.0.0.2/32", endpoint.getJSONArray("address").getString(0))
        assertEquals(1, endpoint.getJSONArray("address").length())
        val peer = endpoint.getJSONArray("peers").getJSONObject(0)
        assertEquals("0.0.0.0/0", peer.getJSONArray("allowed_ips").getString(0))
        assertEquals(1, peer.getJSONArray("allowed_ips").length())
        assertEquals(source, profile.sourceJson)
        peer.put("address", "2001:db8::1")
        val bad = JSONObject(source).put("endpoints", JSONArray().put(endpoint)).toString()
        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.parse(bad).runtimeJson(false)
        }
    }

    @Test
    fun `legacy DNS addresses are inspected without interpreting URLs as prefixes`() {
        fun legacy(address: String): String = JSONObject(profileJson()).apply {
            val server = getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
            server.remove("server")
            server.remove("type")
            server.put("address", address)
            server.put("address_strategy", "ipv6_only")
        }.toString()
        val source = legacy("https://1.1.1.1/dns-query")
        val profile = SingboxDesktopProfile.parse(source)
        val dns = JSONObject(profile.runtimeJson(false)).getJSONObject("dns")
        val server = dns.getJSONArray("servers").getJSONObject(0)
        assertEquals("https://1.1.1.1/dns-query", server.getString("address"))
        assertEquals("ipv4_only", server.getString("address_strategy"))
        assertEquals(source, profile.sourceJson)
        assertThrows(IllegalArgumentException::class.java) {
            SingboxDesktopProfile.parse(legacy("https://[2001:db8::1]/dns-query")).runtimeJson(false)
        }
    }

    @Test
    fun `legacy DNS address filters do not receive incompatible query type rules`() {
        val source = JSONObject(profileJson()).apply {
            val rules = getJSONObject("dns").getJSONArray("rules")
            rules.put(JSONObject().put("ip_cidr", "10.0.0.0/8").put("server", "bootstrap"))
            rules.put(JSONObject().put("action", "route-options").put("strategy", "prefer_ipv6"))
        }.toString()
        val dns = JSONObject(SingboxDesktopProfile.parse(source).runtimeJson(false)).getJSONObject("dns")
        val rules = dns.getJSONArray("rules")
        assertEquals(2, rules.length())
        assertFalse(rules.getJSONObject(0).has("query_type"))
        assertEquals("10.0.0.0/8", rules.getJSONObject(1).getString("ip_cidr"))
    }

    @Test
    fun `existing predefined DNS answers remain unchanged`() {
        val source = JSONObject(profileJson()).apply {
            val rules = getJSONObject("dns").getJSONArray("rules")
            rules.put(
                JSONObject().put("domain", "blocked.example").put("action", "predefined").put("rcode", "NXDOMAIN"),
            )
        }.toString()
        val runtime = JSONObject(SingboxDesktopProfile.parse(source).runtimeJson(false))
        val rules = runtime.getJSONObject("dns").getJSONArray("rules")
        val predefined = rules.getJSONObject(2)
        assertEquals("predefined", predefined.getString("action"))
        assertEquals("NXDOMAIN", predefined.getString("rcode"))
    }

    @Test
    fun `endpoint peers count as upstreams and resolver tags remain intact`() {
        val source = JSONObject(profileJson()).apply {
            put("outbounds", JSONArray().put(JSONObject().put("type", "direct")))
            put(
                "endpoints",
                JSONArray().put(
                    JSONObject()
                        .put("type", "wireguard")
                        .put("address", "10.0.0.2/32")
                        .put("domain_resolver", JSONObject().put("server", "bootstrap").put("rewrite_ttl", 60))
                        .put("peers", JSONArray().put(JSONObject().put("address", "peer.example"))),
                ),
            )
        }.toString()
        val profile = SingboxDesktopProfile.parse(source)
        assertEquals(listOf("peer.example"), profile.upstreamHosts)
        val endpoint = JSONObject(profile.runtimeJson(false)).getJSONArray("endpoints").getJSONObject(0)
        val resolver = endpoint.getJSONObject("domain_resolver")
        assertEquals("bootstrap", resolver.getString("server"))
        assertEquals(60, resolver.getInt("rewrite_ttl"))
        assertEquals("ipv4_only", resolver.getString("strategy"))
        assertEquals("10.0.0.2/32", endpoint.getString("address"))
    }

    @Test
    fun `nested legacy filters retain compatible DNS options without adding query type`() {
        for ((filter, value) in listOf(
            "ip_is_private" to true,
            "rule_set" to JSONArray().put("geoip"),
            "rule_set_ip_cidr_accept_empty" to true,
        )) {
            val source = JSONObject(profileJson()).apply {
                val rules = getJSONObject("dns").getJSONArray("rules")
                rules.getJSONObject(0).getJSONArray("rules").getJSONObject(0).put(filter, value)
                rules.put(
                    JSONObject().put("action", "route-options").put("strategy", "prefer_ipv6").put("timeout", "3s"),
                )
            }.toString()
            val rules = JSONObject(SingboxDesktopProfile.parse(source).runtimeJson(false))
                .getJSONObject("dns").getJSONArray("rules")
            assertEquals(2, rules.length())
            assertFalse(rules.getJSONObject(0).has("query_type"))
            assertEquals("3s", rules.getJSONObject(1).getString("timeout"))
            assertFalse(rules.getJSONObject(1).has("strategy"))
        }
    }

    @Test
    fun `IPv4 runtime rejects nested route overrides and IPv6 only WireGuard prefixes`() {
        val invalidSources = listOf(
            JSONObject(profileJson()).apply {
                getJSONObject("route").getJSONArray("rules").put(
                    JSONObject().put("rules", JSONArray().put(JSONObject().put("override_address", "2001:db8::1"))),
                )
            },
            JSONObject(profileJson()).put(
                "endpoints", JSONArray().put(JSONObject().put("type", "wireguard").put("address", "fd00::2/128")),
            ),
            JSONObject(profileJson()).put(
                "endpoints",
                JSONArray().put(
                    JSONObject().put("type", "wireguard").put(
                        "peers", JSONArray().put(JSONObject().put("allowed_ips", JSONArray().put("::/0"))),
                    ),
                ),
            ),
        )
        for (source in invalidSources) {
            val profile = SingboxDesktopProfile.parse(source.toString())
            assertThrows(IllegalArgumentException::class.java) { profile.runtimeJson(false) }
        }
    }

    private fun profileJson(server: String = "proxy.example", dnsServer: String = "1.1.1.1") = """
        {
          "inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
          "outbounds":[{"type":"socks","server":"$server","server_port":1080,
                        "domain_resolver":"bootstrap","inet6_bind_address":"::1"}],
          "dns":{"servers":[{"type":"udp","tag":"bootstrap","server":"$dnsServer"}],
                 "rules":[{"type":"logical","rules":[{"domain":["example.org"],"strategy":"prefer_ipv6"}]}]},
          "route":{"default_domain_resolver":{"server":"bootstrap","strategy":"prefer_ipv6"},
                   "rules":[{"action":"resolve","strategy":"prefer_ipv6"}]}
        }
    """.trimIndent()
}
