package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork

class DesktopRoutingGroupDraftTest {
    private val empty = RoutingGroup("group-1", "Новая группа", false, RoutingGroupAction.Auto)

    @Test
    fun `text fields become canonical sources and an empty group turns on once it has sources`() {
        val group = DesktopRoutingGroupDraft(empty).copy(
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
        ).toggleRuleSet("geosite:telegram").toGroup()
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
        val draft = DesktopRoutingGroupDraft(original)
        assertEquals(RoutingGroupActionKind.BLOCK, draft.actionKind)
        val group = draft.toggleRuleSet("geosite:discord").toggleRuleSet("geosite:youtube").toGroup()
        assertFalse(group.enabled)
        assertTrue(group.matchAll)
        assertEquals(listOf("geosite:telegram", "geosite:discord"), group.sources.ruleSets)
        assertEquals(listOf(RoutingNetwork.UDP), group.sources.networks)
        assertEquals(listOf("quic"), group.sources.protocols)
        val enabled = DesktopRoutingGroupDraft(
            original.copy(enabled = true),
        ).copy(actionKind = RoutingGroupActionKind.DIRECT).toGroup()
        assertTrue(enabled.enabled)
        assertEquals(RoutingGroupAction.Direct, enabled.action)
        assertEquals(
            RoutingGroupAction.Auto,
            DesktopRoutingGroupDraft(original).copy(actionKind = RoutingGroupActionKind.AUTO).toGroup().action,
        )
        val cleared = DesktopRoutingGroupDraft(
            original.copy(enabled = true, sources = RoutingGroupSources(domains = listOf("a.example"))),
        )
            .copy(domains = "").toGroup()
        assertFalse(cleared.enabled, "a group without sources is switched off")
    }

    @Test
    fun `picked processes are appended once`() {
        val process = DesktopRunningProcess("telegram-desktop", "/opt/Telegram/telegram-desktop")
        val draft = DesktopRoutingGroupDraft(empty).withProcess(process).withProcess(process)
        assertEquals("telegram-desktop", draft.processNames)
        assertEquals("ssh\ntelegram-desktop", draft.copy(processNames = "ssh").withProcess(process).processNames)
    }

    @Test
    fun `invalid input identifies the field without exposing values`() {
        val draft = DesktopRoutingGroupDraft(empty)
        fun message(change: DesktopRoutingGroupDraft) = assertThrows(IllegalArgumentException::class.java) {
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
