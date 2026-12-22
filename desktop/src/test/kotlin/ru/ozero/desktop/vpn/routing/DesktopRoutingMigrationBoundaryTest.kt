package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRoutingMigrationBoundaryTest {
    @Test
    fun `only the disabled placeholder without other selectors is discarded`() {
        val placeholder = DesktopRoutingRule(
            "empty", 1, false, processNames = listOf("ozero-new-rule.exe"), action = DesktopRoutingAction.BLOCK,
        )
        val rules = listOf(
            placeholder,
            placeholder.copy(id = "enabled", enabled = true),
            placeholder.copy(id = "named", processNames = listOf("user.exe")),
            placeholder.copy(id = "path", processPaths = listOf("/usr/bin/browser")),
            placeholder.copy(id = "domain", domains = listOf("proxy.example")),
            placeholder.copy(id = "suffix", domainSuffixes = listOf("example.net")),
            placeholder.copy(id = "ip", ipCidrs = listOf("192.0.2.0/24")),
        )
        val migrated = DesktopRoutingConfigJson.fromLegacy(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, rules))
        assertTrue(migrated.groups.first().sources.isEmpty())
        rules.drop(1).zip(migrated.groups.drop(1)).forEach { (rule, group) ->
            assertEquals(rule.id, group.id)
            assertEquals(rule.enabled, group.enabled)
            assertEquals(rule.processNames, group.sources.processNames)
            assertEquals(rule.processPaths, group.sources.processPaths)
            assertEquals(rule.domains, group.sources.domains)
            assertEquals(rule.domainSuffixes, group.sources.domainSuffixes)
            assertEquals(rule.ipCidrs, group.sources.ipCidrs)
        }
        assertEquals(migrated, DesktopRoutingConfigJson.fromJson(DesktopRoutingConfigJson.toJson(migrated)))
    }

    @Test
    fun `noncanonical suffixes and invisible keyword separators are rejected by desktop validation`() {
        val sources = listOf(
            RoutingGroupSources(domainSuffixes = listOf("EXAMPLE.org")),
            RoutingGroupSources(domainKeywords = listOf("proxy\u007fserver")),
            RoutingGroupSources(domainKeywords = listOf("proxy server")),
        )
        for (source in sources) {
            val group = RoutingGroup("group", "Group", true, RoutingGroupAction.Auto, source)
            assertThrows(IllegalArgumentException::class.java) { DesktopRoutingConfigJson.validateGroup(group) }
        }
    }

    @Test
    fun `unavailable remote list cannot broaden a migrated AND group in DNS or domain inspection`() {
        val remote = RemoteRuleSet("remote", "https://example.net/list.srs", RuleSetKind.DOMAIN)
        val group = RoutingGroup(
            "group", "Group", true, RoutingGroupAction.Direct,
            RoutingGroupSources(remoteRuleSets = listOf(remote), domains = listOf("proxy.example")),
            matchAll = true,
        )
        val config = RoutingConfig(listOf(group), RoutingGroupAction.Block, false)
        val result = RoutingConfigInspector.checkDomain(
            config, "proxy.example", ru.ozero.shared.routing.RoutingRuleSetFiles.None, RuleSetDomainMatcher.Unavailable,
        )
        assertNull(result.group)
        assertEquals(RoutingGroupAction.Block, result.action)
        assertEquals(listOf(remote.url), result.missingRuleSets)
        assertThrows(IllegalArgumentException::class.java) { compile(config) }
    }

    @Test
    fun `blocked final action is never overridden by a connectivity probe`() {
        val group = RoutingGroup(
            "group", "Group", true, RoutingGroupAction.Block,
            RoutingGroupSources(domains = listOf("blocked.example")), RoutingDnsMode.DIRECT, matchAll = true,
        )
        val config = RoutingConfig(listOf(group), RoutingGroupAction.Block, false)
        val compiled = compile(config, probe = true)
        assertEquals("block", compiled.routeRules.getJSONObject(0).getString("outbound"))
        assertEquals("block", compiled.routeRules.getJSONObject(1).getString("outbound"))
        assertTrue(
            (0 until compiled.routeRules.length()).none {
                compiled.routeRules.getJSONObject(it).optJSONArray("domain")
                    ?.toList()?.contains("probe.example") == true
            },
        )
        assertFalse(compiled.usesDirectDns)
        assertEquals(1, compiled.dnsRules.length())
        assertEquals("fake", compiled.dnsRules.getJSONObject(0).getString("server"))
    }

    private fun compile(config: RoutingConfig, probe: Boolean = false, resolver: String? = null) =
        RoutingConfigSingboxCompiler.compile(
            config = config,
            activeEngine = DesktopRoutingEngineOutbound("bridge", isBridge = true),
            engineOutbounds = emptyMap(),
            files = ru.ozero.shared.routing.RoutingRuleSetFiles.None,
            fakeipServerTag = "fake",
            directDnsServerTag = "direct",
            resolveServerTag = resolver,
            probeHosts = if (probe) listOf("probe.example") else emptyList(),
            directAllowed = false,
        )
}
