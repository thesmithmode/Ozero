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
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetKind

class RoutingRulePreviewTest {
    @Test
    fun `preview messages use selected language and retain match details`() {
        assertEquals(
            "Enter a valid domain without a page URL or IP address.",
            routingRulePreviewMessage(RoutingRulePreviewResult.InvalidDomain, "en"),
        )
        val matched = group("example", RoutingGroupSources(domains = listOf("example.org")), RoutingGroupAction.Block)
        assertEquals(
            "First match: 1. example → Block",
            routingRulePreviewMessage(RoutingRulePreviewResult.Match(matched, 1), "en"),
        )
    }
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
        val disabled = suffix.copy(id = "disabled", enabled = false)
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

    @Test
    fun `all selector kinds report missing connection context`() {
        val source = RoutingGroupSources(
            domainRegexes = listOf("^example"),
            ipCidrs = listOf("192.0.2.0/24"),
            ports = listOf(443),
            portRanges = listOf("1000:2000"),
            networks = listOf(RoutingNetwork.TCP),
            protocols = listOf("tls"),
            processNames = listOf("browser"),
            processPaths = listOf("/bin/browser"),
            userIds = listOf(1000),
        )
        val rule = group("context", source)
        val result = RoutingRulePreview.check(config(rule), "example.org") as RoutingRulePreviewResult.Uncertain
        assertEquals(rule, result.group)
        assertEquals(1, result.priority)
        assertEquals(
            listOf(
                "регулярное выражение", "IP-адрес", "порт", "сеть TCP/UDP", "протокол", "приложение", "пользователь",
            ),
            result.reasons,
        )
        assertEquals(null, result.fallback)
    }

    @Test
    fun `uncertain reasons retain selector order in first eligible group`() {
        val skipped = group("skipped", RoutingGroupSources(domains = listOf("other.org")))
        val uncertain = group(
            "uncertain",
            RoutingGroupSources(
                ruleSets = listOf("geosite:telegram"),
                domains = listOf("example.org"),
                domainSuffixes = listOf("example.org"),
                domainKeywords = listOf("example"),
                domainRegexes = listOf("^example"),
                ipCidrs = listOf("192.0.2.0/24"),
                ports = listOf(443),
                networks = listOf(RoutingNetwork.TCP),
                protocols = listOf("tls"),
                processNames = listOf("browser"),
                userIds = listOf(1000),
            ),
            matchAll = true,
        )
        val later = group("later", RoutingGroupSources(domains = listOf("example.org")))
        assertEquals(
            RoutingRulePreviewResult.Uncertain(
                uncertain, 2,
                listOf(
                    "списки GeoSite/GeoIP или SRS", "регулярное выражение", "IP-адрес", "порт",
                    "сеть TCP/UDP", "протокол", "приложение", "пользователь",
                ),
            ),
            RoutingRulePreview.check(config(skipped, uncertain, later), "example.org") { _, _ -> null },
        )
    }

    @Test
    fun `range and executable path alone still require connection context`() {
        val cases = listOf(
            RoutingGroupSources(portRanges = listOf("1000:2000")) to "порт",
            RoutingGroupSources(processPaths = listOf("/usr/bin/browser")) to "приложение",
        )
        for ((sources, reason) in cases) {
            val first = group("context", sources)
            val second = group("exact", RoutingGroupSources(domains = listOf("example.org")))
            assertEquals(
                RoutingRulePreviewResult.Uncertain(first, 1, listOf(reason)),
                RoutingRulePreview.check(config(first, second), "example.org"),
            )
            assertEquals(
                RoutingRulePreviewResult.Match(second, 2),
                RoutingRulePreview.check(config(first.copy(enabled = false), second), "example.org"),
            )
        }
    }

    @Test
    fun `suffix boundaries and selector combinations follow group semantics`() {
        val suffix = group("suffix", RoutingGroupSources(domainSuffixes = listOf("example.org")))
        assertEquals(
            RoutingRulePreviewResult.Match(suffix, 1),
            RoutingRulePreview.check(config(suffix), "example.org"),
        )
        assertEquals(
            RoutingRulePreviewResult.Match(suffix, 1),
            RoutingRulePreview.check(config(suffix), "a.example.org"),
        )
        val mixed = group(
            "mixed",
            RoutingGroupSources(domains = listOf("other.org"), domainKeywords = listOf("absent"), userIds = listOf(1)),
            matchAll = true,
        )
        assertEquals(
            RoutingRulePreviewResult.Default(RoutingGroupAction.Block),
            RoutingRulePreview.check(config(mixed), "example.org"),
        )
        val allKnown = group(
            "known",
            RoutingGroupSources(domains = listOf("example.org"), domainSuffixes = listOf("example.org")),
            matchAll = true,
        )
        assertEquals(
            RoutingRulePreviewResult.Match(allKnown, 1),
            RoutingRulePreview.check(config(allKnown), "example.org"),
        )
        val noMatch = mixed.copy(matchAll = false, sources = RoutingGroupSources(domainKeywords = listOf("absent")))
        assertEquals(
            RoutingRulePreviewResult.Default(RoutingGroupAction.Block),
            RoutingRulePreview.check(config(noMatch), "example.org"),
        )
    }

    @Test
    fun `IP only and mixed catalog lists preserve uncertainty without querying IP as a domain`() {
        val ip = group("ip", RoutingGroupSources(ruleSets = listOf("geoip:telegram")))
        var calls = 0
        val ipResult = RoutingRulePreview.check(config(ip), "example.org") { _, _ ->
            calls++
            false
        }
        assertEquals(0, calls)
        assertEquals(
            RoutingRulePreviewResult.Uncertain(ip, 1, listOf("списки GeoSite/GeoIP или SRS")),
            ipResult,
        )
        val mixed = group("mixed", RoutingGroupSources(ruleSets = listOf("geosite:telegram", "geoip:telegram")))
        val mixedResult = RoutingRulePreview.check(config(mixed), "example.org") { filtered, _ ->
            assertEquals(listOf("geosite:telegram"), filtered.ruleSets)
            true
        }
        assertEquals(RoutingRulePreviewResult.Match(mixed, 1), mixedResult)
        val missing = RoutingRulePreview.check(config(mixed), "example.org") { _, _ -> false }
        assertTrue(missing is RoutingRulePreviewResult.Uncertain)
        val remoteIp = group(
            "remote",
            RoutingGroupSources(
                remoteRuleSets = listOf(RemoteRuleSet("ip", "https://example.org/ip.srs", RuleSetKind.IP)),
            ),
        )
        val remoteResult = RoutingRulePreview.check(config(remoteIp), "example.org") { _, _ -> error("unexpected") }
        assertTrue(remoteResult is RoutingRulePreviewResult.Uncertain)
    }

    @Test
    fun `private fallback retains final action and disabled groups are skipped`() {
        val disabled = group("disabled", RoutingGroupSources(domains = listOf("example.org")), enabled = false)
        val result = RoutingRulePreview.check(
            RoutingConfig(groups = listOf(disabled), finalAction = RoutingGroupAction.Direct),
            "example.org",
        )
        assertEquals(
            RoutingRulePreviewResult.Uncertain(
                null, null, listOf("адрес назначения и доступ к локальной сети"), RoutingGroupAction.Direct,
            ),
            result,
        )
        assertEquals(RoutingRulePreviewResult.InvalidDomain, RoutingRulePreview.check(config(disabled), ""))
    }
}
