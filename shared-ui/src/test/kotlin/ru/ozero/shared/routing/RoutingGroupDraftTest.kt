package ru.ozero.shared.routing

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.DnsProvider
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetKind

class RoutingGroupDraftTest {
    @Test
    fun `editing preserves remote lists and selector order through serialization`() {
        val remote = RemoteRuleSet("custom", "https://example.org/rules.srs", RuleSetKind.DOMAIN)
        val original = RoutingGroup(
            id = "group",
            name = "Original",
            enabled = true,
            action = RoutingGroupAction.engine("singbox"),
            sources = RoutingGroupSources(
                remoteRuleSets = listOf(remote),
                networks = listOf(RoutingNetwork.UDP),
                protocols = listOf("quic"),
            ),
            matchAll = true,
        )
        val edited = RoutingGroupDraft(original).copy(
            name = " Edited ",
            actionKind = RoutingGroupActionKind.DIRECT,
            dnsMode = RoutingDnsMode.TUNNEL,
            networks = setOf(RoutingNetwork.TCP, RoutingNetwork.UDP),
            protocols = setOf("tls", "quic"),
        ).toGroup()
        assertEquals("Edited", edited.name)
        assertEquals(RoutingGroupAction.Direct, edited.action)
        assertEquals(listOf(RoutingNetwork.UDP, RoutingNetwork.TCP), edited.sources.networks)
        assertEquals(listOf("quic", "tls"), edited.sources.protocols)
        assertEquals(listOf(remote), edited.sources.remoteRuleSets)
        assertTrue(edited.matchAll)
        val withoutRemote = RoutingGroupDraft(original).copy(remoteRuleSetIds = emptySet()).toGroup()
        assertTrue(withoutRemote.sources.remoteRuleSets.isEmpty())
        assertEquals(original.sources.networks, withoutRemote.sources.networks)
        val config = RoutingConfig(groups = listOf(edited), dnsProvider = DnsProvider.QUAD9)
        assertEquals(config, RoutingConfigCodec.fromJson(RoutingConfigCodec.toJson(config)))
    }

    @Test
    fun `invalid fields cannot be saved and empty drafts stay disabled`() {
        val empty = RoutingGroup("group", "Group", false, RoutingGroupAction.Auto)
        val draft = RoutingGroupDraft(empty)
        assertFalse(draft.toGroup().enabled)
        assertFalse(draft.copy(domains = "EXAMPLE.ORG.").toGroup().enabled)
        assertTrue(draft.copy(domains = "EXAMPLE.ORG.").toGroup(creating = true).enabled)
        assertFalse(draft.toGroup(creating = true).enabled)
        assertEquals(listOf("example.org"), draft.copy(domains = "EXAMPLE.ORG.").toGroup().sources.domains)
        for (invalid in listOf(
            draft.copy(name = " "),
            draft.copy(domains = "192.0.2.1"),
            draft.copy(ipCidrs = "not-an-address"),
            draft.copy(ports = "70000"),
            draft.copy(ports = "2000:1000"),
            draft.copy(userIds = "-1"),
            draft.copy(domainRegexes = "("),
            draft.copy(actionKind = RoutingGroupActionKind.ENGINE, engineId = null),
        )) {
            assertThrows(IllegalArgumentException::class.java) { invalid.toGroup() }
        }
    }

    @Test
    fun `legacy missing DNS defaults to engine while unknown DNS is rejected`() {
        val json = JSONObject(RoutingConfigCodec.toJson(RoutingConfig(dnsProvider = DnsProvider.GOOGLE)))
        json.remove("dnsProvider")
        assertEquals(DnsProvider.ENGINE, RoutingConfigCodec.fromJson(json.toString()).dnsProvider)
        json.put("dnsProvider", "UNKNOWN")
        assertThrows(IllegalArgumentException::class.java) { RoutingConfigCodec.fromJson(json.toString()) }
    }
}
