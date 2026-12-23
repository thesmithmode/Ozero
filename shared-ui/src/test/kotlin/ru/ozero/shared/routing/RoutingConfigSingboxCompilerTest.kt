package ru.ozero.shared.routing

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
    private val engine = RoutingEngineOutbound("engine")
    private val bridge = RoutingEngineOutbound("engine", isBridge = true)
    private val allFiles = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry) = "/usr/lib/ozero/rulesets/${entry.fileName}"
        override fun remotePath(remote: RemoteRuleSet) = "/home/u/.local/state/ozero/rulesets/remote-${remote.id}.srs"
    }

    private fun compile(
        config: RoutingConfig,
        active: RoutingEngineOutbound = engine,
        files: RoutingRuleSetFiles = allFiles,
        directAllowed: Boolean = true,
        probe: List<String> = emptyList(),
        engines: Map<String, RoutingEngineOutbound> = emptyMap(),
    ) = RoutingConfigSingboxCompiler.compile(
        config = config,
        activeEngine = active,
        engineOutbounds = engines,
        files = files,
        fakeipServerTag = "fake",
        directDnsServerTag = "direct-dns",
        resolveServerTag = "resolve",
        probeHosts = probe,
        directAllowed = directAllowed,
    )

    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }

    @Test
    fun `IP selectors resolve through protected DNS before route decisions`() {
        val group = RoutingGroup(
            "ip", "IP", true, RoutingGroupAction.Block,
            RoutingGroupSources(ipCidrs = listOf("203.0.113.0/24"), ruleSets = listOf("geoip:telegram")),
            matchAll = true,
        )
        val config = RoutingConfig(listOf(group), RoutingGroupAction.Auto, privateDirect = false)
        val rules = compile(config).routeRules.objects()
        assertEquals("resolve", rules.first().getString("action"))
        assertEquals("resolve", rules.first().getString("server"))
        assertEquals(1, rules.count { it.optString("action") == "resolve" })
        assertEquals("block", rules[1].getString("outbound"))
        assertEquals("and", rules[1].getString("mode"))
        assertThrows(IllegalArgumentException::class.java) {
            RoutingConfigSingboxCompiler.compile(
                config = config,
                activeEngine = engine,
                files = allFiles,
                fakeipServerTag = "fake",
                directDnsServerTag = "direct-dns",
            )
        }
        val android = RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = engine,
            files = allFiles,
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            android = true,
        )
        assertTrue(android.routeRules.objects().none { it.optString("action") == "resolve" })
        val privateRules = compile(RoutingConfig(privateDirect = true)).routeRules.objects()
        assertEquals("resolve", privateRules.first().getString("action"))
        val domainOnly = compile(
            RoutingConfig(
                listOf(group.copy(sources = RoutingGroupSources(domains = listOf("a.com")))),
                privateDirect = false,
            ),
        ).routeRules.objects()
        assertTrue(domainOnly.none { it.optString("action") == "resolve" })
    }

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
    fun `probe exceptions follow all user rules and never override a blocked final action`() {
        val groups = listOf(
            RoutingGroup(
                "domain", "Domain", true, RoutingGroupAction.Block,
                RoutingGroupSources(domains = listOf("probe.example")),
            ),
            RoutingGroup(
                "process", "Process", true, RoutingGroupAction.Block,
                RoutingGroupSources(processPaths = listOf("/usr/bin/python3")),
            ),
            RoutingGroup(
                "ip", "IP", true, RoutingGroupAction.Block,
                RoutingGroupSources(ipCidrs = listOf("203.0.113.0/24")),
            ),
        )
        val direct = compile(
            RoutingConfig(groups, RoutingGroupAction.Direct, privateDirect = false),
            probe = listOf("probe.example"),
        )
        val routes = direct.routeRules.objects()
        assertEquals(
            listOf("resolve", "route", "route", "route", "route", "route"),
            routes.map { it.getString("action") },
        )
        assertEquals(
            listOf("block", "block", "block", "engine", "direct"),
            routes.drop(1).map { it.getString("outbound") },
        )
        assertTrue(routes[1].getJSONArray("domain").toList().contains("probe.example"))
        assertTrue(routes[4].getJSONArray("domain").toList().contains("probe.example"))
        assertEquals("fake", direct.dnsRules.objects().first().getString("server"))

        for (finalAction in listOf(RoutingGroupAction.Block, RoutingGroupAction.Auto)) {
            val compiled = compile(
                RoutingConfig(emptyList(), finalAction, privateDirect = false),
                probe = listOf("probe.example"),
            )
            assertTrue(compiled.routeRules.objects().none { it.has("domain") })
            assertTrue(compiled.dnsRules.objects().none { it.has("domain") })
        }
    }

    @Test
    fun `blocked final action keeps ordered domain rules for routes and DNS`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "blocked", "Blocked", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("probe.example")),
                ),
                RoutingGroup(
                    "direct", "Direct", true, RoutingGroupAction.Direct,
                    RoutingGroupSources(domains = listOf("other.example")),
                ),
            ),
            finalAction = RoutingGroupAction.Block,
            privateDirect = false,
        )
        val compiled = compile(config, probe = listOf("probe.example"))
        val routes = compiled.routeRules.objects()
        val dns = compiled.dnsRules.objects()

        assertEquals(listOf("block", "direct", "block"), routes.map { it.getString("outbound") })
        assertEquals(listOf("fake", "direct-dns", "fake"), dns.map { it.getString("server") })
        assertEquals(listOf("probe.example"), routes[0].getJSONArray("domain").toList())
        assertEquals(listOf("other.example"), routes[1].getJSONArray("domain").toList())
        assertEquals(listOf("probe.example"), dns[0].getJSONArray("domain").toList())
        assertEquals(listOf("other.example"), dns[1].getJSONArray("domain").toList())
        assertFalse(routes.last().has("domain"))
        assertFalse(dns.last().has("domain"))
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
        assertThrows(IllegalArgumentException::class.java) {
            compile(config, files = RoutingRuleSetFiles.None)
        }

        val available = compile(config)
        assertTrue(available.skippedGroups.isEmpty())
        val logical = available.routeRules.getJSONObject(1)
        assertEquals("logical", logical.getString("type"))
        assertEquals("and", logical.getString("mode"))
        assertEquals(
            listOf(remote.tag),
            logical.getJSONArray("rules").getJSONObject(0).getJSONArray("rule_set").toList(),
        )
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
        val rules = out.routeRules.objects().drop(1)
        val probe = rules.single { it.optJSONArray("domain")?.toList() == listOf("ipapi.co") }
        assertEquals("engine", probe.getString("outbound"))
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
        val private = rules[rules.size - 3]
        assertTrue(private.getBoolean("ip_is_private"))
        assertEquals("direct", private.getString("outbound"))
        assertEquals(probe.toString(), rules[rules.size - 2].toString())
        assertEquals(JSONObject().put("action", "route").put("outbound", "direct").toString(), rules.last().toString())
        assertEquals("direct", out.finalTag)
        assertFalse(out.finalIsBridge)

        // Earlier IP and process predicates cannot be decided safely from a DNS question.
        assertFalse(out.usesDirectDns)
        val dns = out.dnsRules.objects()
        assertEquals(listOf("fake"), dns.map { it.getString("server") })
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
        assertEquals("resolve", dns[1].getString("server"))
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
        val keys = out.routeRules.objects().drop(1).dropLast(1).map {
            (it.keySet() - setOf("action", "outbound")).single()
        }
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
            out.routeRules.getJSONObject(1).getJSONArray("rule_set").toList(),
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
        assertEquals("logical", first.getString("type"))
        assertEquals("and", first.getString("mode"))
        assertEquals(2, first.getJSONArray("rules").length())
        val dns = out.dnsRules.objects()
        // The earlier process matcher prevents selecting direct DNS for the later group.
        assertEquals(listOf("fake"), dns.map { it.getString("server") })
    }

    @Test
    fun `missing rule sets reject both AND and OR groups before routing`() {
        for (matchAll in listOf(true, false)) {
            val group = RoutingGroup(
                "google", "Google", true, RoutingGroupAction.Direct,
                RoutingGroupSources(ruleSets = listOf("geosite:google"), domains = listOf("example.com")),
                matchAll = matchAll,
            )
            assertThrows(IllegalArgumentException::class.java) {
                compile(
                    RoutingConfig(listOf(group), RoutingGroupAction.Auto, false),
                    files = RoutingRuleSetFiles.None,
                )
            }
        }
    }

    @Test
    fun `removed and unavailable engines are never replaced with direct routing`() {
        for (id in listOf("masterdns", "MasterDNS", "unknown")) {
            val group = RoutingGroup(
                "engine",
                "Engine",
                true,
                RoutingGroupAction.engine(id),
                RoutingGroupSources(domains = listOf("example.com")),
            )
            assertThrows(IllegalArgumentException::class.java) {
                compile(RoutingConfig(listOf(group), RoutingGroupAction.Direct, false))
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            compile(
                RoutingConfig(finalAction = RoutingGroupAction.engine("masterdns")),
                engines = mapOf("masterdns" to engine),
            )
        }
    }

    @Test
    fun `Android uses package names and rejects unsupported selectors`() {
        val group = RoutingGroup(
            "app",
            "App",
            true,
            RoutingGroupAction.Auto,
            RoutingGroupSources(processNames = listOf("org.example.app")),
        )
        fun androidCompile(group: RoutingGroup) = RoutingConfigSingboxCompiler.compile(
            config = RoutingConfig(listOf(group), privateDirect = false),
            activeEngine = engine,
            fakeipServerTag = "fake",
            directDnsServerTag = "direct-dns",
            android = true,
        )
        assertTrue(androidCompile(group).routeRules.getJSONObject(0).has("package_name"))
        for (sources in listOf(
            RoutingGroupSources(processPaths = listOf("/usr/bin/app")),
            RoutingGroupSources(userIds = listOf(1000)),
        )) {
            assertThrows(IllegalArgumentException::class.java) { androidCompile(group.copy(sources = sources)) }
        }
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
        val other = RoutingEngineOutbound("ozero-engine-abc")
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
    fun `remote domain labels cannot select direct DNS or make later groups decidable`() {
        val remote = RemoteRuleSet("mine", "https://example.org/list.srs", RuleSetKind.DOMAIN)
        val remoteGroup = RoutingGroup(
            "remote", "Remote", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        val later = RoutingGroup(
            "later", "Later", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("later.example")),
        )
        for (android in listOf(false, true)) {
            val remoteOnly = RoutingConfigSingboxCompiler.compile(
                RoutingConfig(listOf(remoteGroup), privateDirect = false),
                engine, files = allFiles, fakeipServerTag = "fake", directDnsServerTag = "direct-dns",
                resolveServerTag = "resolve", android = android,
            )
            val resolves = remoteOnly.routeRules.objects().filter { it.optString("action") == "resolve" }
            assertEquals(if (android) 0 else 1, resolves.size)
            if (!android) assertEquals("resolve", resolves.single().getString("server"))
            val out = RoutingConfigSingboxCompiler.compile(
                RoutingConfig(listOf(remoteGroup, later), RoutingGroupAction.Direct, privateDirect = false),
                engine, files = allFiles, fakeipServerTag = "fake", directDnsServerTag = "direct-dns",
                resolveServerTag = "resolve", android = android,
            )
            assertFalse(out.usesDirectDns)
            assertEquals(listOf("fake"), out.dnsRules.objects().map { it.getString("server") })
            val remoteRule = out.routeRules.objects().first { it.has("rule_set") }
            assertEquals(listOf(remote.tag), remoteRule.getJSONArray("rule_set").toList())
        }
    }

    @Test
    fun `remote selectors do not weaken DNS decisions for AND or OR groups`() {
        val remote = RemoteRuleSet("mine", "https://example.org/list.srs", RuleSetKind.DOMAIN)
        val group = RoutingGroup(
            "mixed", "Mixed", true, RoutingGroupAction.Direct,
            RoutingGroupSources(remoteRuleSets = listOf(remote), domains = listOf("safe.example")),
        )
        val or = compile(RoutingConfig(listOf(group), privateDirect = false), active = bridge)
        val orDns = or.dnsRules.objects()
        assertEquals(listOf("direct-dns", "fake"), orDns.map { it.getString("server") })
        assertEquals(listOf("safe.example"), orDns.first().getJSONArray("domain").toList())
        assertTrue(orDns.none { it.has("rule_set") })
        assertEquals("resolve", or.routeRules.objects().first().getString("action"))
        assertTrue(or.routeRules.objects().any { it.has("rule_set") })

        val and = compile(RoutingConfig(listOf(group.copy(matchAll = true)), privateDirect = true))
        assertFalse(and.usesDirectDns)
        assertEquals(listOf("fake"), and.dnsRules.objects().map { it.getString("server") })
        assertTrue(and.routeRules.objects().any { it.has("ip_is_private") })
        assertTrue(and.routeRules.objects().any { it.optString("mode") == "and" })
    }

    @Test
    fun `catalog domain selectors retain direct DNS before an opaque remote list`() {
        val remote = RemoteRuleSet("mine", "https://example.org/list.srs", RuleSetKind.DOMAIN)
        val catalog = RoutingGroup(
            "catalog", "Catalog", true, RoutingGroupAction.Direct,
            RoutingGroupSources(ruleSets = listOf("geosite:google")),
        )
        val opaque = RoutingGroup(
            "remote", "Remote", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        val out = compile(RoutingConfig(listOf(catalog, opaque), privateDirect = false))
        val dns = out.dnsRules.objects()
        assertEquals(listOf("direct-dns", "fake"), dns.map { it.getString("server") })
        assertEquals(listOf("rs-geosite-google"), dns.first().getJSONArray("rule_set").toList())
        assertFalse(dns.last().has("rule_set"))
    }

    @Test
    fun `same rule set tag cannot resolve to different files during compilation`() {
        val remote = RemoteRuleSet("common", "https://example.org/common.srs", RuleSetKind.DOMAIN)
        val first = RoutingGroup(
            "one", "One", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        val config = RoutingConfig(listOf(first, first.copy(id = "two")), privateDirect = false)
        val stable = compile(config)
        assertEquals(1, stable.ruleSets.length())
        var calls = 0
        val changing = object : RoutingRuleSetFiles {
            override fun catalogPath(entry: RuleSetEntry): String? = null
            override fun remotePath(remote: RemoteRuleSet): String = "/rules/${calls++}.srs"
        }
        assertThrows(IllegalArgumentException::class.java) { compile(config, files = changing) }
    }

    @Test
    fun `explicit tunnel DNS requires a protected resolver even without IP selectors`() {
        val group = RoutingGroup(
            "domain", "Domain", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("example.org")),
            dnsMode = RoutingDnsMode.TUNNEL,
        )
        val config = RoutingConfig(listOf(group), privateDirect = false)
        for (invalid in listOf(null, "", "bad tag")) {
            assertThrows(IllegalArgumentException::class.java) {
                RoutingConfigSingboxCompiler.compile(
                    config, engine, fakeipServerTag = "fake", directDnsServerTag = "direct-dns",
                    resolveServerTag = invalid, android = true,
                )
            }
        }
        val valid = RoutingConfigSingboxCompiler.compile(
            config, engine, fakeipServerTag = "fake", directDnsServerTag = "direct-dns",
            resolveServerTag = "resolve", android = true,
        )
        assertEquals(listOf("resolve", "fake"), valid.dnsRules.objects().map { it.getString("server") })
    }

    @Test
    fun `port constraints prevent later direct DNS while OR domains remain decidable`() {
        val mixed = RoutingGroup(
            "mixed", "Mixed", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("mixed.example"), ports = listOf(443)),
        )
        val later = RoutingGroup(
            "later", "Later", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("later.example")),
        )
        for (matchAll in listOf(false, true)) {
            val result = compile(
                RoutingConfig(listOf(mixed.copy(matchAll = matchAll), later), RoutingGroupAction.Direct, false),
            )
            val dns = result.dnsRules.objects()
            assertEquals(!matchAll, result.usesDirectDns)
            assertEquals(
                if (matchAll) listOf("fake") else listOf("direct-dns", "fake"),
                dns.map { it.getString("server") },
            )
            if (!matchAll) assertEquals(listOf("mixed.example"), dns.first().getJSONArray("domain").toList())
            assertTrue(dns.none { it.optJSONArray("domain")?.toList()?.contains("later.example") == true })
        }
    }

    @Test
    fun `explicit tunnel DNS precedes later direct domains and respects direct prohibition`() {
        val tunnel = RoutingGroup(
            "tunnel", "Tunnel", true, RoutingGroupAction.Auto,
            RoutingGroupSources(domains = listOf("tunnel.example")),
            dnsMode = RoutingDnsMode.TUNNEL,
        )
        val direct = RoutingGroup(
            "direct", "Direct", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("direct.example")),
        )
        val config = RoutingConfig(listOf(tunnel, direct), RoutingGroupAction.Block, false)
        val allowed = compile(config).dnsRules.objects()
        assertEquals(listOf("resolve", "direct-dns", "fake"), allowed.map { it.getString("server") })
        assertEquals(listOf("tunnel.example"), allowed[0].getJSONArray("domain").toList())
        assertEquals(listOf("direct.example"), allowed[1].getJSONArray("domain").toList())
        assertThrows(IllegalArgumentException::class.java) { compile(config, directAllowed = false) }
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
