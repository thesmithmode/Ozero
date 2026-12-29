package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetKind

class RoutingGroupDraftDesktopCasesTest {
    private val empty = RoutingGroup("group-1", "Новая группа", false, RoutingGroupAction.Auto)

    @Test
    fun `remote list limit rejects additions but allows editing`() {
        val entries = (0 until RoutingModelRules.MAX_VALUES).map {
            RemoteRuleSet("rule$it", "https://example.org/$it.srs", RuleSetKind.DOMAIN)
        }
        val draft = RoutingGroupDraft(empty).copy(remoteRuleSets = entries)
        assertThrows(RoutingDraftFailure::class.java) {
            draft.saveRemoteRuleSet(null, "new", "https://example.org/new.srs", RuleSetKind.DOMAIN)
        }
        val edited = draft.saveRemoteRuleSet("rule0", "renamed", "https://example.org/new.srs", RuleSetKind.IP)
        assertEquals(RoutingModelRules.MAX_VALUES, edited.remoteRuleSets.size)
        assertEquals("renamed", edited.remoteRuleSets.first().id)
        assertTrue(edited.remoteRuleSetIds.isEmpty())
    }

    @Test
    fun `text fields become canonical sources and a new group with sources turns on`() {
        val group = RoutingGroupDraft(empty).copy(
            name = "  Работа ",
            actionKind = RoutingGroupActionKind.ENGINE,
            engineId = "warp",
            dnsMode = RoutingDnsMode.TUNNEL,
            domains = "Corp.Example.\n\ncorp.example",
            domainSuffixes = ".intranet.example",
            domainKeywords = "jira\njira",
            domainRegexes = "^git[0-9]+\\.",
            ipCidrs = "10.1.2.3\n2001:db8::/32",
            ports = "443\n1000:2000\n443",
            processNames = "ssh",
            processPaths = "/usr/bin/ssh",
            userIds = "1000",
        ).toggleRuleSet("geosite:telegram").toGroup(creating = true)
        assertEquals("Работа", group.name)
        assertTrue(group.enabled)
        assertEquals(RoutingGroupAction.engine("warp"), group.action)
        assertEquals(RoutingDnsMode.TUNNEL, group.dnsMode)
        val s = group.sources
        assertEquals(listOf("geosite:telegram"), s.ruleSets)
        assertEquals(listOf("corp.example"), s.domains)
        assertEquals(listOf("intranet.example"), s.domainSuffixes)
        assertEquals(listOf("jira"), s.domainKeywords)
        assertEquals(listOf("^git[0-9]+\\."), s.domainRegexes)
        assertEquals(listOf("10.1.2.3/32", "2001:db8::/32"), s.ipCidrs)
        assertEquals(listOf(443), s.ports)
        assertEquals(listOf("1000:2000"), s.portRanges)
        assertEquals(listOf("ssh"), s.processNames)
        assertEquals(listOf("/usr/bin/ssh"), s.processPaths)
        assertEquals(listOf(1000), s.userIds)
    }

    @Test
    fun `editing keeps hidden selectors, list order and a user-disabled switch`() {
        val original = RoutingGroup(
            "g", "G", false, RoutingGroupAction.Block,
            RoutingGroupSources(
                ruleSets = listOf("geosite:youtube", "geosite:telegram"),
                networks = listOf(RoutingNetwork.UDP),
                protocols = listOf("quic"),
            ),
            matchAll = true,
        )
        val draft = RoutingGroupDraft(original)
        assertEquals(RoutingGroupActionKind.BLOCK, draft.actionKind)
        val group = draft.toggleRuleSet("geosite:discord").toggleRuleSet("geosite:youtube").toGroup()
        assertFalse(group.enabled)
        assertTrue(group.matchAll)
        assertEquals(listOf("geosite:telegram", "geosite:discord"), group.sources.ruleSets)
        assertEquals(listOf(RoutingNetwork.UDP), group.sources.networks)
        assertEquals(listOf("quic"), group.sources.protocols)
        val enabled = RoutingGroupDraft(
            original.copy(enabled = true),
        ).copy(actionKind = RoutingGroupActionKind.DIRECT).toGroup()
        assertTrue(enabled.enabled)
        assertEquals(RoutingGroupAction.Direct, enabled.action)
        assertEquals(
            RoutingGroupAction.Auto,
            RoutingGroupDraft(original).copy(actionKind = RoutingGroupActionKind.AUTO).toGroup().action,
        )
        val cleared = RoutingGroupDraft(
            original.copy(enabled = true, sources = RoutingGroupSources(domains = listOf("a.example"))),
        )
            .copy(domains = "").toGroup()
        assertFalse(cleared.enabled, "a group without sources is switched off")
    }

    @Test
    fun `selected language identifies invalid fields without exposing input`() {
        val draft = RoutingGroupDraft(empty).copy(domains = "bad domain")
        val error = assertThrows(RoutingDraftFailure::class.java) { draft.toGroup(languageTag = "en") }
        assertEquals("Check the domain.", error.message)
    }

    @Test
    fun `invalid input identifies the field without exposing values`() {
        val draft = RoutingGroupDraft(empty)
        fun message(change: RoutingGroupDraft) = assertThrows(IllegalArgumentException::class.java) {
            change.toGroup()
        }.message
        assertEquals("Введите название группы.", message(draft.copy(name = " ")))
        assertEquals(
            "Выберите движок.",
            message(draft.copy(actionKind = RoutingGroupActionKind.ENGINE, engineId = null)),
        )
        assertEquals("Проверьте поле «домен».", message(draft.copy(domains = "bad domain")))
        assertEquals("Проверьте поле «суффикс домена».", message(draft.copy(domainSuffixes = "-")))
        assertEquals("Проверьте поле «IP-адрес или подсеть».", message(draft.copy(ipCidrs = "300.1.1.1")))
        assertEquals("Проверьте порт. Допустимы значения от 1 до 65535.", message(draft.copy(ports = "70000")))
        assertEquals("Проверьте порт. Допустимы значения от 1 до 65535.", message(draft.copy(ports = "0")))
        assertEquals("Проверьте порт. Допустимы значения от 1 до 65535.", message(draft.copy(ports = "http")))
        assertEquals("Проверьте UID пользователя.", message(draft.copy(userIds = "-1")))
        assertEquals("Domain regex is invalid", message(draft.copy(domainRegexes = "(")))
        assertEquals("Process paths must be absolute", message(draft.copy(processPaths = "bin/ssh")))
    }
}
