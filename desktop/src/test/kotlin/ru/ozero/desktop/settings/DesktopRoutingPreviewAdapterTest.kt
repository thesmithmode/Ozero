package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.desktop.vpn.routing.RuleSetDomainMatcher
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetEntry
import ru.ozero.shared.routingui.RuleSetKind

class DesktopRoutingPreviewAdapterTest {
    @Test
    fun `preview uses the selected language for invalid domains and default actions`() {
        val config = RoutingConfig(finalAction = RoutingGroupAction.Block, privateDirect = false)
        assertEquals(
            "Enter a valid domain without a page URL or IP address.",
            desktopRoutingPreviewMessage(config, "192.0.2.1", checker, "en"),
        )
        assertEquals(
            "No group matched → default route: Block",
            desktopRoutingPreviewMessage(config, "example.org", checker, "en"),
        )
    }
    private val files = object : RoutingRuleSetFiles {
        override fun catalogPath(entry: RuleSetEntry): String? =
            if (entry.id == "geosite:telegram") "/lists/telegram.srs" else null

        override fun remotePath(remote: RemoteRuleSet): String? = null
    }

    private val calls = mutableListOf<Pair<String, String>>()
    private val checker = DesktopRoutingValueChecker(files) { block ->
        block(
            RuleSetDomainMatcher { path, domain ->
                calls += path to domain
                domain == "telegram.org"
            },
        )
    }

    @Test
    fun `local domain lists distinguish matches misses and missing files`() {
        val source = RoutingGroupSources(ruleSets = listOf("geosite:telegram"))
        assertEquals(true, previewRoutingRuleSets(checker, source, "telegram.org"))
        assertEquals(false, previewRoutingRuleSets(checker, source, "example.org"))
        assertEquals(
            listOf("/lists/telegram.srs" to "telegram.org", "/lists/telegram.srs" to "example.org"),
            calls,
        )
        val missing = source.copy(ruleSets = listOf("geosite:telegram", "geosite:google"))
        assertEquals(true, previewRoutingRuleSets(checker, missing, "telegram.org"))
        assertNull(previewRoutingRuleSets(checker, missing, "example.org"))
        assertNull(previewRoutingRuleSets(checker, source, "curl"))
    }

    @Test
    fun `earlier unknown selectors prevent a later confident match`() {
        val first = RoutingGroup(
            "ip", "IPv6", true, RoutingGroupAction.Block,
            RoutingGroupSources(ipCidrs = listOf("2001:db8::/32")),
        )
        val later = RoutingGroup(
            "domain", "Domain", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("example.org")),
        )
        val config = RoutingConfig(listOf(first, later), privateDirect = false)
        val uncertain = desktopRoutingPreviewMessage(config, "example.org", checker)
        assertTrue(uncertain.contains("IPv6"))
        assertTrue(uncertain.contains("не определён"))
        val reordered = desktopRoutingPreviewMessage(config.copy(groups = listOf(later, first)), "example.org", checker)
        assertTrue(reordered.contains("Domain"))
        assertTrue(reordered.contains("приоритет 1"))
        assertTrue(calls.isEmpty())
    }

    @Test
    fun `missing remote list and matcher failure remain uncertain`() {
        val remote = RemoteRuleSet("mine", "https://example.org/mine.srs", RuleSetKind.DOMAIN)
        val group = RoutingGroup(
            "lists", "Lists", true, RoutingGroupAction.Block,
            RoutingGroupSources(remoteRuleSets = listOf(remote)),
        )
        val config = RoutingConfig(listOf(group), privateDirect = false)
        assertTrue(desktopRoutingPreviewMessage(config, "example.org", checker).contains("не определён"))
        val failing = DesktopRoutingValueChecker(files) { block ->
            block(RuleSetDomainMatcher { _, _ -> error("Invalid rule-set") })
        }
        val local = group.copy(sources = RoutingGroupSources(ruleSets = listOf("geosite:telegram")))
        assertTrue(
            desktopRoutingPreviewMessage(config.copy(groups = listOf(local)), "example.org", failing)
                .contains("не определён"),
        )
    }

    @Test
    fun `process probes trim input and IPv6 literals are invalid domains`() {
        val group = RoutingGroup(
            "process", "Process", true, RoutingGroupAction.Block,
            RoutingGroupSources(processNames = listOf("app.exe")),
        )
        val config = RoutingConfig(listOf(group), privateDirect = false)
        assertTrue(DesktopRoutingValueChecker.isProcess(" app.exe "))
        assertFalse(DesktopRoutingValueChecker.isProcess("2001:db8::1"))
        assertTrue(desktopRoutingPreviewMessage(config, " app.exe ", checker).contains("Process"))
        assertTrue(desktopRoutingPreviewMessage(config, "2001:db8::1", checker).contains("корректный домен"))
        assertTrue(calls.isEmpty())
    }
}
