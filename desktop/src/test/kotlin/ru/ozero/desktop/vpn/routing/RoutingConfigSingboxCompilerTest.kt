package ru.ozero.desktop.vpn.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RoutingPresets
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

class RoutingConfigSingboxCompilerTest {
    private val engine = DesktopRoutingEngineOutbound("engine")
    private val bridge = DesktopRoutingEngineOutbound("engine", isBridge = true)
    private val allFiles = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry) = "/usr/lib/ozero/rulesets/${entry.fileName}"
        override fun remotePath(remote: RemoteRuleSet) = "/home/u/.local/state/ozero/rulesets/remote-${remote.id}.srs"
    }

    private fun compile(
        config: RoutingConfig,
        active: DesktopRoutingEngineOutbound = engine,
        files: RoutingRuleSetFiles = allFiles,
        directAllowed: Boolean = true,
        probe: List<String> = emptyList(),
        engines: Map<String, DesktopRoutingEngineOutbound> = emptyMap(),
    ) = RoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = active,
        engineOutbounds = engines,
        files = files,
        fakeipServerTag = "fake",
        directDnsServerTag = "direct-dns",
        resolveServerTag = if (active.isBridge) "resolve" else null,
        probeHosts = probe,
        directAllowed = directAllowed,
    )

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    @Test
    fun `only the connectivity probe uses the bridge with a direct default`() {
        val config = RoutingConfig(finalAction = RoutingGroupAction.Direct, privateDirect = false)
        val out = compile(config, active = bridge, probe = listOf("probe.example"))
        val rules = out.routeRules.objects()
        assertEquals(listOf("resolve", "route", "route"), rules.map { it.getString("action") })
        assertEquals("resolve", rules.first().getString("server"))
        assertEquals(listOf("engine"), rules[1].getJSONArray("preferred_by").toList())
        assertEquals("direct", rules.last().getString("outbound"))
        assertEquals(listOf("fake", "direct-dns"), out.dnsRules.objects().map { it.getString("server") })
        assertFalse(out.finalIsBridge)

        for (invalid in listOf(null, "", "bad tag")) {
            assertThrows(IllegalArgumentException::class.java) {
                RoutingConfigSingboxCompiler.compile(
                    config,
                    bridge,
                    fakeipServerTag = "fake",
                    directDnsServerTag = "direct",
                    resolveServerTag = invalid,
                    probeHosts = listOf("probe.example"),
                )
            }
        }
    }

    @Test
    fun `missing remote AND predicate skips direct group and an IP list never decides DNS`() {
        val remote = RemoteRuleSet("mine", "https://e.com/m.srs", RuleSetKind.IP)
        val group = RoutingGroup(
            "remote",
            "Remote",
            true,
            RoutingGroupAction.Direct,
            RoutingGroupSources(remoteRuleSets = listOf(remote), domains = listOf("edge.example")),
            matchAll = true,
        )
        val config = RoutingConfig(listOf(group), privateDirect = false)
        val missing = compile(config, files = RoutingRuleSetFiles.None)
        assertEquals(listOf(remote.url), missing.missingRuleSets)
        assertEquals(listOf(group.id), missing.skippedGroups)
        assertEquals(1, missing.routeRules.length())
        assertFalse(missing.usesDirectDns)

        val available = compile(config)
        assertTrue(available.skippedGroups.isEmpty())
        assertEquals(listOf(remote.tag), available.routeRules.getJSONObject(0).getJSONArray("rule_set").toList())
        assertFalse(available.usesDirectDns)
    }

    @Test
    fun `kill switch suppresses explicitly requested direct DNS on an engine group`() {
        val group = RoutingGroup(
            "tunnel",
            "Tunnel",
            true,
            RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("edge.example")),
            RoutingDnsMode.DIRECT,
        )
        val config = RoutingConfig(listOf(group), privateDirect = false)
        assertTrue(compile(config).usesDirectDns)
        val restricted = compile(config, directAllowed = false)
        assertFalse(restricted.usesDirectDns)
        assertEquals("fake", restricted.dnsRules.objects().single().getString("server"))
        assertEquals("engine", restricted.routeRules.getJSONObject(0).getString("outbound"))
    }

    @Test
    fun `russia preset routes blocked lists through the engine and the rest direct with direct DNS`() {
        val out = compile(RoutingPresets.russia(), probe = listOf("ipapi.co"))
        val rules = out.routeRules.objects()
        assertEquals(JSONArray().put("ipapi.co").toString(), rules.first().getJSONArray("domain").toString())
        assertEquals("engine", rules.first().getString("outbound"))
        val blocked = rules.single {
            it.optJSONArray("rule_set")?.toString() ==
                JSONArray(
                    listOf("rs-geosite-ru-blocked", "rs-geoip-ru-blocked", "rs-geoip-ru-blocked-community"),
                ).toString()
        }
        assertEquals("engine", blocked.getString("outbound"))
        val telegramProcess = rules.single {
            it.has("process_name") &&
                it.getJSONArray("process_name").toList().contains("telegram-desktop")
        }
        assertEquals("engine", telegramProcess.getString("outbound"))
        assertTrue(
            rules.none {
                it.optJSONArray("rule_set")?.toList()?.contains("rs-geosite-category-ads") == true
            },
            "disabled groups are not compiled"
        )
        val private = rules[rules.size - 2]
        assertTrue(private.getBoolean("ip_is_private"))
        assertEquals("direct", private.getString("outbound"))
        assertEquals(JSONObject().put("action", "route").put("outbound", "direct").toString(), rules.last().toString())
        assertEquals("direct", out.finalTag)
        assertFalse(out.finalIsBridge)

        assertTrue(out.usesDirectDns)
        val dns = out.dnsRules.objects()
        assertEquals("fake", dns.first().getString("server"))
        val blockedDns = dns.single { it.optJSONArray("rule_set")?.toList()?.contains("rs-geosite-ru-blocked") == true }
        // IP-only rule-sets are never used for DNS decisions.
        assertEquals(listOf("rs-geosite-ru-blocked"), blockedDns.getJSONArray("rule_set").toList())
        assertEquals("fake", blockedDns.getString("server"))
        assertEquals(JSONObject().put("action", "route").put("server", "direct-dns").toString(), dns.last().toString())
        assertEquals(
            listOf(
                "rs-geosite-google",
                "rs-geoip-google",
                "rs-geosite-youtube",
                "rs-geosite-telegram",
                "rs-geoip-telegram",
            ),
            out.ruleSets.objects().map { it.getString("tag") }.take(5),
        )
        out.ruleSets.objects().forEach {
            assertEquals("local", it.getString("type"))
            assertEquals("binary", it.getString("format"))
            assertTrue(it.getString("path").startsWith("/usr/lib/ozero/rulesets/"))
        }
        assertTrue(out.skippedGroups.isEmpty())
        assertTrue(out.missingRuleSets.isEmpty())
    }

    @Test
    fun `direct groups resolve directly and N-20 is fixed for a full-tunnel default`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "ru",
                    "RU",
                    true,
                    RoutingGroupAction.Direct,
                    RoutingGroupSources(domainSuffixes = listOf("ru")),
                ),
                RoutingGroup(
                    "tun",
                    "Tunnel DNS",
                    true,
                    RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("x.ru")),
                    RoutingDnsMode.TUNNEL,
                ),
            ),
            finalAction = RoutingGroupAction.Auto,
            privateDirect = false,
        )
        val out = compile(config)
        val dns = out.dnsRules.objects()
        assertEquals("direct-dns", dns[0].getString("server"))
        assertEquals("fake", dns[1].getString("server"))
        assertEquals("fake", dns.last().getString("server"))
        assertTrue(out.usesDirectDns)
        assertTrue(out.routeRules.objects().none { it.has("ip_is_private") })
        assertEquals("engine", out.finalTag)
    }

    @Test
    fun `without direct DNS a single FakeIP catch-all remains`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "b",
                    "B",
                    true,
                    RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("ads.com")),
                ),
            ),
            privateDirect = false,
        )
        val out = compile(config)
        assertFalse(out.usesDirectDns)
        assertEquals(
            listOf(JSONObject().put("action", "route").put("server", "fake").toString()),
            out.dnsRules.objects().map {
                it.toString()
            }
        )
        assertEquals("block", out.routeRules.objects().first().getString("outbound"))
    }

    @Test
    fun `every matcher kind becomes its own OR rule`() {
        val sources = RoutingGroupSources(
            ruleSets = listOf("geosite:telegram"),
            remoteRuleSets = listOf(RemoteRuleSet("mine", "https://e.com/m.srs", RuleSetKind.DOMAIN)),
            domains = listOf("a.com"),
            domainSuffixes = listOf("b.com"),
            domainKeywords = listOf("kw"),
            domainRegexes = listOf("^r"),
            ipCidrs = listOf("10.0.0.0/8"),
            ports = listOf(443),
            portRanges = listOf("1000:2000"),
            networks = listOf(RoutingNetwork.UDP),
            protocols = listOf("quic"),
            processNames = listOf("curl"),
            processPaths = listOf("/usr/bin/curl"),
            userIds = listOf(1000),
        )
        val out =
            compile(
                RoutingConfig(
                    listOf(RoutingGroup("g", "G", true, RoutingGroupAction.Auto, sources)),
                    RoutingGroupAction.Block,
                    false,
                ),
            )
        val keys = out.routeRules.objects().dropLast(1).map { (it.keySet() - setOf("action", "outbound")).single() }
        assertEquals(
            listOf(
                "rule_set",
                "domain",
                "domain_suffix",
                "domain_keyword",
                "domain_regex",
                "ip_cidr",
                "port",
                "port_range",
                "network",
                "protocol",
                "process_name",
                "process_path",
                "user_id",
            ),
            keys,
        )
        assertEquals(
            listOf("rs-geosite-telegram", "remote-mine"),
            out.routeRules.getJSONObject(0).getJSONArray("rule_set").toList(),
        )
        assertEquals(
            listOf("udp"),
            out.routeRules.objects().single {
                it.has("network")
            }.getJSONArray("network").toList()
        )
        assertEquals(
            listOf("/home/u/.local/state/ozero/rulesets/remote-mine.srs"),
            out.ruleSets.objects().filter {
                it.getString("tag") ==
                    "remote-mine"
            }.map { it.getString("path") }
        )
        assertEquals("block", out.finalTag)
    }

    @Test
    fun `AND groups compile to one rule and reach DNS only when purely domain based`() {
        val mixed =
            RoutingGroup(
                "m",
                "M",
                true,
                RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("a.com"), processNames = listOf("curl")),
                matchAll = true,
            )
        val pure =
            RoutingGroup(
                "p",
                "P",
                true,
                RoutingGroupAction.Direct,
                RoutingGroupSources(domains = listOf("b.com"), domainSuffixes = listOf("c.com")),
                matchAll = true,
            )
        val out = compile(RoutingConfig(listOf(mixed, pure), RoutingGroupAction.Auto, false))
        val first = out.routeRules.getJSONObject(0)
        assertTrue(first.has("domain") && first.has("process_name"))
        val dns = out.dnsRules.objects()
        assertEquals(2, dns.size)
        assertTrue(dns[0].has("domain") && dns[0].has("domain_suffix"))
        assertEquals("direct-dns", dns[0].getString("server"))
    }

    @Test
    fun `match all group with unavailable rule set is skipped without direct DNS broadening`() {
        val group = RoutingGroup(
            "google",
            "Google",
            true,
            RoutingGroupAction.Direct,
            RoutingGroupSources(ruleSets = listOf("geosite:google"), domains = listOf("example.com")),
            matchAll = true,
        )
        val config = RoutingConfig(listOf(group), RoutingGroupAction.Auto, false)

        val out = compile(config, files = RoutingRuleSetFiles.None)

        assertEquals(listOf("google"), out.skippedGroups)
        assertEquals(listOf("geosite:google"), out.missingRuleSets)
        assertTrue(out.routeRules.objects().none { it.has("rule_set") || it.has("domain") })
        assertFalse(out.usesDirectDns)
        assertTrue(out.dnsRules.objects().none { it.optString("server") == "direct-dns" })
    }

    @Test
    fun `non match all group retains domain when rule set is unavailable`() {
        val group = RoutingGroup(
            "google",
            "Google",
            true,
            RoutingGroupAction.Direct,
            RoutingGroupSources(
                ruleSets = listOf("geosite:google"),
                domains = listOf("example.com"),
            ),
            matchAll = false,
        )
        val out = compile(
            RoutingConfig(listOf(group), RoutingGroupAction.Auto, false),
            files = RoutingRuleSetFiles.None,
        )

        assertTrue(out.skippedGroups.isEmpty())
        assertEquals(listOf("geosite:google"), out.missingRuleSets)
        assertTrue(out.routeRules.objects().any { it.optJSONArray("domain")?.toList() == listOf("example.com") })
    }

    @Test
    fun `missing rule-set files skip only what is unavailable`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "only-lists",
                    "L",
                    true,
                    RoutingGroupAction.Auto,
                    RoutingGroupSources(
                        ruleSets = listOf("geosite:google"),
                        remoteRuleSets = listOf(RemoteRuleSet("r", "https://e.com/r.srs", RuleSetKind.IP)),
                    ),
                ),
                RoutingGroup(
                    "mixed",
                    "M",
                    true,
                    RoutingGroupAction.Auto,
                    RoutingGroupSources(ruleSets = listOf("geosite:discord"), processNames = listOf("Discord")),
                ),
            ),
            finalAction = RoutingGroupAction.Direct,
        )
        val out = compile(config, files = RoutingRuleSetFiles.None)
        assertEquals(listOf("only-lists"), out.skippedGroups)
        assertEquals(listOf("geosite:google", "https://e.com/r.srs", "geosite:discord"), out.missingRuleSets)
        assertEquals(0, out.ruleSets.length())
        assertTrue(out.routeRules.objects().none { it.has("rule_set") })
        assertTrue(out.routeRules.objects().any { it.has("process_name") })
    }

    @Test
    fun `bridge targets resolve first and carry preferred_by`() {
        val config =
            RoutingConfig(
                listOf(
                    RoutingGroup(
                        "g",
                        "G",
                        true,
                        RoutingGroupAction.Auto,
                        RoutingGroupSources(domains = listOf("a.com")),
                    ),
                ),
                RoutingGroupAction.Auto,
                false,
            )
        val out = compile(config, active = bridge, probe = listOf("ipapi.co"))
        val rules = out.routeRules.objects()
        assertEquals(
            JSONObject().put("action", "resolve").put("server", "resolve").toString(),
            rules.first().toString(),
        )
        assertEquals(listOf("engine"), rules[1].getJSONArray("preferred_by").toList())
        assertEquals(listOf("engine"), rules.last().getJSONArray("preferred_by").toList())
        assertTrue(out.finalIsBridge)
        assertThrows(IllegalArgumentException::class.java) {
            RoutingConfigSingboxCompiler.compile(config, bridge, fakeipServerTag = "f", directDnsServerTag = "d")
        }
    }

    @Test
    fun `engine actions need a live outbound and Direct is refused when not allowed`() {
        val warp =
            RoutingConfig(
                listOf(
                    RoutingGroup(
                        "g",
                        "G",
                        true,
                        RoutingGroupAction.engine("warp"),
                        RoutingGroupSources(ports = listOf(1)),
                    ),
                ),
                RoutingGroupAction.Auto,
                false,
            )
        assertThrows(IllegalArgumentException::class.java) { compile(warp) }
        val other = DesktopRoutingEngineOutbound("ozero-engine-abc")
        assertEquals(
            "ozero-engine-abc",
            compile(warp, engines = mapOf("warp" to other)).routeRules.getJSONObject(0).getString("outbound"),
        )
        val failure =
            assertThrows(IllegalArgumentException::class.java) {
                compile(RoutingPresets.russia(), directAllowed = false)
            }
        assertEquals(RoutingConfigSingboxCompiler.DIRECT_UNAVAILABLE, failure.message)
        // Private-direct is silently dropped where Direct is unavailable (Windows kill switch).
        val windows = compile(RoutingPresets.fullTunnel(), directAllowed = false)
        assertTrue(windows.routeRules.objects().none { it.has("ip_is_private") })
        assertFalse(windows.usesDirectDns)
    }

    @Test
    fun `rule explosion is bounded`() {
        val groups = (0 until 100).map { i ->
            RoutingGroup(
                "g$i",
                "G",
                true,
                RoutingGroupAction.Auto,
                RoutingGroupSources(
                    domains = listOf("a$i.com"),
                    domainSuffixes = listOf("b.com"),
                    domainKeywords = listOf("k"),
                    ipCidrs = listOf("10.0.0.0/8"),
                    ports = listOf(1),
                    networks = listOf(RoutingNetwork.TCP),
                    processNames = listOf("p"),
                    processPaths = listOf("/p"),
                    userIds = listOf(1),
                    protocols = listOf("tls"),
                    domainRegexes = listOf("r"),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            compile(RoutingConfig(groups, RoutingGroupAction.Auto, false))
        }
    }

    private fun JSONArray.toList(): List<Any> = (0 until length()).map { get(it) }
}
