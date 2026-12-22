package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutingGroupModelTest {
    @Test
    fun actionCarriesEngineOnlyForEngineKind() {
        assertEquals("warp", RoutingGroupAction.engine("warp").engineId)
        assertFailsWith<IllegalArgumentException> { RoutingGroupAction(RoutingGroupActionKind.ENGINE) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupAction(RoutingGroupActionKind.AUTO, "warp") }
        assertFailsWith<IllegalArgumentException> { RoutingGroupAction.engine("-bad id") }
    }

    @Test
    fun remoteRuleSetRequiresHttpsAndIdentifier() {
        val remote = RemoteRuleSet("my-list", "https://example.com/a/b.srs", RuleSetKind.DOMAIN)
        assertEquals("remote-my-list", remote.tag)
        assertFailsWith<IllegalArgumentException> { RemoteRuleSet("x", "http://example.com/a.srs", RuleSetKind.IP) }
        assertFailsWith<IllegalArgumentException> { RemoteRuleSet("x", "https://exa mple.com/a.srs", RuleSetKind.IP) }
        assertFailsWith<IllegalArgumentException> { RemoteRuleSet("", "https://example.com/a.srs", RuleSetKind.IP) }
    }

    @Test
    fun sourcesValidateEveryKind() {
        val full = RoutingGroupSources(
            ruleSets = listOf("geosite:telegram"),
            remoteRuleSets = listOf(RemoteRuleSet("r", "https://e.com/r.srs", RuleSetKind.IP)),
            domains = listOf("a.com"),
            domainSuffixes = listOf("b.com"),
            domainKeywords = listOf("kw"),
            domainRegexes = listOf("^x"),
            ipCidrs = listOf("10.0.0.0/8"),
            ports = listOf(443),
            portRanges = listOf("1000:2000", ":80", "8000:"),
            networks = listOf(RoutingNetwork.UDP),
            protocols = listOf("quic"),
            processNames = listOf("curl"),
            processPaths = listOf("/usr/bin/curl"),
            userIds = listOf(0),
        )
        assertEquals(12, full.matcherCount())
        assertFalse(full.isEmpty())
        assertTrue(RoutingGroupSources().isEmpty())
        assertEquals(1, RoutingGroupSources(remoteRuleSets = full.remoteRuleSets).matcherCount())
        assertEquals(1, RoutingGroupSources(portRanges = listOf("1:2")).matcherCount())
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(ruleSets = listOf("geosite:nope")) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(domains = listOf(" a.com")) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(domains = listOf("a", "a")) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(ports = listOf(0)) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(ports = listOf(1, 1)) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(portRanges = listOf("2:1")) }
        assertFailsWith<IllegalArgumentException> {
            RoutingGroupSources(networks = listOf(RoutingNetwork.TCP, RoutingNetwork.TCP))
        }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(protocols = listOf("gopher")) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(userIds = listOf(-1)) }
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(userIds = listOf(5, 5)) }
        val dup = RemoteRuleSet("r", "https://e.com/r.srs", RuleSetKind.IP)
        assertFailsWith<IllegalArgumentException> { RoutingGroupSources(remoteRuleSets = listOf(dup, dup)) }
    }

    @Test
    fun portRangeSyntax() {
        assertTrue(RoutingModelRules.isPortRange("1:65535"))
        assertTrue(RoutingModelRules.isPortRange("5:"))
        assertTrue(RoutingModelRules.isPortRange(":5"))
        assertFalse(RoutingModelRules.isPortRange(":"))
        assertFalse(RoutingModelRules.isPortRange("0:5"))
        assertFalse(RoutingModelRules.isPortRange("5:70000"))
        assertFalse(RoutingModelRules.isPortRange("70000:"))
        assertFalse(RoutingModelRules.isPortRange("a:b"))
    }

    @Test
    fun enabledGroupNeedsSourcesAndValidName() {
        assertFailsWith<IllegalArgumentException> {
            RoutingGroup("g", "Группа", enabled = true, action = RoutingGroupAction.Auto)
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingGroup("g", " ", enabled = false, action = RoutingGroupAction.Auto)
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingGroup("g", "x".repeat(65), enabled = false, action = RoutingGroupAction.Auto)
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingGroup("bad id", "x", enabled = false, action = RoutingGroupAction.Auto)
        }
        val disabled = RoutingGroup("g", "Группа", enabled = false, action = RoutingGroupAction.Auto)
        assertFalse(disabled.enabled)
    }

    @Test
    fun effectiveDnsModeFollowsAction() {
        val src = RoutingGroupSources(domains = listOf("a.ru"))
        fun group(action: RoutingGroupAction, dns: RoutingDnsMode) = RoutingGroup("g", "g", true, action, src, dns)
        assertEquals(RoutingDnsMode.DIRECT, group(RoutingGroupAction.Direct, RoutingDnsMode.AUTO).effectiveDnsMode)
        assertEquals(RoutingDnsMode.TUNNEL, group(RoutingGroupAction.Auto, RoutingDnsMode.AUTO).effectiveDnsMode)
        assertEquals(RoutingDnsMode.TUNNEL, group(RoutingGroupAction.Block, RoutingDnsMode.AUTO).effectiveDnsMode)
        assertEquals(RoutingDnsMode.TUNNEL, group(RoutingGroupAction.Direct, RoutingDnsMode.TUNNEL).effectiveDnsMode)
        assertEquals(RoutingDnsMode.DIRECT, group(RoutingGroupAction.Auto, RoutingDnsMode.DIRECT).effectiveDnsMode)
    }

    @Test
    fun configAllowsIdenticalRemoteRuleSetAcrossGroupsAndRejectsConflictingDefinitions() {
        fun group(id: String, remote: RemoteRuleSet) = RoutingGroup(
            id = id,
            name = id,
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        val first = RemoteRuleSet("shared", "https://example.com/a.srs", RuleSetKind.DOMAIN)
        val identical = RemoteRuleSet("shared", "https://example.com/a.srs", RuleSetKind.DOMAIN)
        assertEquals(2, RoutingConfig(groups = listOf(group("one", first), group("two", identical))).groups.size)

        val differentUrl = RemoteRuleSet("shared", "https://example.com/b.srs", RuleSetKind.DOMAIN)
        val differentKind = RemoteRuleSet("shared", "https://example.com/a.srs", RuleSetKind.IP)
        assertFailsWith<IllegalArgumentException> {
            RoutingConfig(groups = listOf(group("one", first), group("two", differentUrl)))
        }
        assertFailsWith<IllegalArgumentException> {
            RoutingConfig(groups = listOf(group("one", first), group("two", differentKind)))
        }
    }

    @Test
    fun configRejectsDuplicateIdsAndTooManyGroups() {
        val g = RoutingGroup("g", "g", false, RoutingGroupAction.Auto)
        assertFailsWith<IllegalArgumentException> { RoutingConfig(groups = listOf(g, g)) }
        assertFailsWith<IllegalArgumentException> {
            RoutingConfig(groups = (0..256).map { RoutingGroup("g$it", "g", false, RoutingGroupAction.Auto) })
        }
        val second = RoutingGroup("h", "h", true, RoutingGroupAction.Direct, RoutingGroupSources(ports = listOf(1)))
        val config = RoutingConfig(groups = listOf(g, second))
        assertEquals(listOf("h"), config.enabledGroups.map { it.id })
        assertTrue(RoutingConfig().privateDirect)
        assertEquals(RoutingGroupAction.Auto, RoutingConfig().finalAction)
    }

    @Test
    fun catalogEntriesAreUniqueAndAddressable() {
        val ids = RuleSetCatalog.entries.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        assertEquals(ids.size, RuleSetCatalog.entries.map { it.tag }.toSet().size)
        assertEquals(ids.size, RuleSetCatalog.entries.map { it.cacheFileName }.toSet().size)
        val telegram = assertNotNull(RuleSetCatalog.find("geoip:telegram"))
        assertEquals(RuleSetKind.IP, telegram.kind)
        assertEquals("geoip-telegram.srs", telegram.fileName)
        assertEquals("rs-geoip-telegram", telegram.tag)
        assertEquals(
            "https://raw.githubusercontent.com/runetfreedom/russia-v2ray-rules-dat/release/sing-box/rule-set-geoip/geoip-telegram.srs",
            telegram.url,
        )
        val malware = assertNotNull(RuleSetCatalog.find("karing:geosite:malware"))
        assertEquals(RuleSetKind.DOMAIN, malware.kind)
        assertFalse(malware.bundled)
        assertEquals("karing-geosite-malware.srs", malware.cacheFileName)
        assertEquals("rs-karing-geosite-malware", malware.tag)
        assertEquals(
            "https://raw.githubusercontent.com/KaringX/karing-ruleset/sing/geo/geosite/malware.srs",
            malware.url,
        )
        assertEquals("rs-geosite-category-ai-not-cn", RuleSetCatalog.find("geosite:category-ai-!cn")?.tag)
        assertNull(RuleSetCatalog.find("geosite:none"))
        assertTrue(RuleSetCatalog.bundled.all { it.origin == RuleSetOrigin.RUNETFREEDOM })
        assertTrue(RuleSetCatalog.entries.all { it.tag.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")) })
    }

    @Test
    fun catalogSearchMatchesIdsAndRussianTitles() {
        assertEquals(RuleSetCatalog.entries, RuleSetCatalog.search("  "))
        assertTrue(RuleSetCatalog.search("телеграм").isEmpty())
        assertEquals(
            setOf("geosite:telegram", "geoip:telegram"),
            RuleSetCatalog.search("Telegram").map { it.id }.toSet(),
        )
        assertTrue(RuleSetCatalog.search("заблокирован").any { it.id == "geosite:ru-blocked" })
    }
}
