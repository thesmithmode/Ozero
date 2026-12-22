package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

class RoutingRulePreviewTest {
    private fun group(
        id: String,
        sources: RoutingGroupSources,
        action: RoutingGroupAction = RoutingGroupAction.Auto,
        matchAll: Boolean = false,
        enabled: Boolean = true,
    ) = RoutingGroup(id, id, enabled, action, sources, matchAll = matchAll)

    private fun config(vararg groups: RoutingGroup) =
        RoutingConfig(groups = groups.toList(), finalAction = RoutingGroupAction.Block, privateDirect = false)

    @Test
    fun `first enabled matching group wins in displayed order`() {
        val suffix = group(
            "suffix",
            RoutingGroupSources(domainSuffixes = listOf("example.org")),
            RoutingGroupAction.Direct,
        )
        val exact = group(
            "exact",
            RoutingGroupSources(domains = listOf("www.example.org")),
            RoutingGroupAction.engine("warp"),
        )
        val disabled = suffix.copy(enabled = false)
        assertEquals(
            RoutingRulePreviewResult.Match(exact, 2),
            RoutingRulePreview.check(config(disabled, exact, suffix), "WWW.Example.org."),
        )
        assertEquals(
            RoutingRulePreviewResult.Match(suffix, 1),
            RoutingRulePreview.check(config(suffix, exact), "www.example.org"),
        )
        assertEquals(
            RoutingRulePreviewResult.Default(RoutingGroupAction.Block),
            RoutingRulePreview.check(config(suffix), "notexample.org"),
        )
        assertEquals(RoutingRulePreviewResult.InvalidDomain, RoutingRulePreview.check(config(suffix), "192.0.2.1"))
        assertEquals(
            RoutingRulePreviewResult.InvalidDomain,
            RoutingRulePreview.check(config(suffix), "https://example.org"),
        )
    }

    @Test
    fun `unknown earlier group prevents claiming a later match`() {
        val ip = group("ip", RoutingGroupSources(ipCidrs = listOf("192.0.2.0/24")), RoutingGroupAction.Direct)
        val domain = group("domain", RoutingGroupSources(domains = listOf("example.org")))
        val result = RoutingRulePreview.check(config(ip, domain), "example.org")
            as RoutingRulePreviewResult.Uncertain
        assertEquals(ip, result.group)
        assertEquals(1, result.priority)
        assertTrue("IP-адрес" in result.reasons)
    }

    @Test
    fun `or can match despite unknown and cannot match all with a false selector`() {
        val mixed = group(
            "mixed",
            RoutingGroupSources(domains = listOf("example.org"), ports = listOf(443)),
        )
        assertEquals(
            RoutingRulePreviewResult.Match(mixed, 1),
            RoutingRulePreview.check(config(mixed), "example.org"),
        )
        val all = mixed.copy(matchAll = true)
        assertTrue(RoutingRulePreview.check(config(all), "example.org") is RoutingRulePreviewResult.Uncertain)
        assertEquals(
            RoutingRulePreviewResult.Default(RoutingGroupAction.Block),
            RoutingRulePreview.check(config(all), "other.org"),
        )
    }

    @Test
    fun `local rule set evidence is used without assuming missing lists match`() {
        val remote = RemoteRuleSet("domains", "https://example.org/list.srs", RuleSetKind.DOMAIN)
        val source = RoutingGroupSources(ruleSets = listOf("geoip:telegram"), remoteRuleSets = listOf(remote))
        val rules = group("rules", source)
        var calls = 0
        val matched = RoutingRulePreview.check(config(rules), "example.org") { filtered, host ->
            calls++
            assertEquals("example.org", host)
            assertTrue(filtered.ruleSets.isEmpty())
            assertEquals(listOf(remote), filtered.remoteRuleSets)
            true
        }
        assertEquals(1, calls)
        assertEquals(RoutingRulePreviewResult.Match(rules, 1), matched)
        assertTrue(
            RoutingRulePreview.check(config(rules), "example.org") { _, _ -> false }
                is RoutingRulePreviewResult.Uncertain,
        )
        val domainOnly = group("domain", RoutingGroupSources(remoteRuleSets = listOf(remote)))
        assertEquals(
            RoutingRulePreviewResult.Default(RoutingGroupAction.Block),
            RoutingRulePreview.check(config(domainOnly), "example.org") { _, _ -> false },
        )
        assertTrue(
            RoutingRulePreview.check(config(domainOnly), "example.org") { _, _ -> error("missing") }
                is RoutingRulePreviewResult.Uncertain,
        )
        assertTrue(
            RoutingRulePreview.check(config(domainOnly), "example.org") is RoutingRulePreviewResult.Uncertain,
        )
    }

    @Test
    fun `keywords and private address fallback are handled without resolving a domain`() {
        val keyword = group("keyword", RoutingGroupSources(domainKeywords = listOf("example")))
        assertEquals(
            RoutingRulePreviewResult.Match(keyword, 1),
            RoutingRulePreview.check(config(keyword), "example.org"),
        )
        val fallback = RoutingRulePreview.check(RoutingConfig(finalAction = RoutingGroupAction.Direct), "example.org")
        assertTrue(fallback is RoutingRulePreviewResult.Uncertain)
        assertFalse(routingRulePreviewMessage(fallback).contains("Первое совпадение"))
    }
}
