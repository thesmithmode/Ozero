package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupActionKind
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetKind

class RoutingPolicyPresentationTest {
    @Test
    fun `automatic DNS reflects the action and direct routing restrictions`() {
        assertEquals(
            "DNS via VPN, direct DNS unavailable",
            routingDnsPreferenceLabel(RoutingDnsMode.AUTO, RoutingGroupActionKind.DIRECT, false, "en"),
        )
        assertEquals(
            "Авто: прямой DNS",
            routingDnsPreferenceLabel(RoutingDnsMode.AUTO, RoutingGroupActionKind.DIRECT, true),
        )
        assertEquals(
            "Авто: через VPN",
            routingDnsPreferenceLabel(RoutingDnsMode.AUTO, RoutingGroupActionKind.AUTO, true),
        )
        assertEquals(
            "Авто: через VPN",
            routingDnsPreferenceLabel(RoutingDnsMode.AUTO, RoutingGroupActionKind.BLOCK, true),
        )
        assertEquals(
            "DNS через VPN, прямой DNS недоступен",
            routingDnsPreferenceLabel(RoutingDnsMode.AUTO, RoutingGroupActionKind.DIRECT, false),
        )
        assertEquals(
            "Прямой DNS",
            routingDnsPreferenceLabel(RoutingDnsMode.DIRECT, RoutingGroupActionKind.AUTO, true),
        )
        assertEquals(
            "DNS через VPN, прямой DNS недоступен",
            routingDnsPreferenceLabel(RoutingDnsMode.DIRECT, RoutingGroupActionKind.AUTO, false),
        )
        assertEquals(
            "Через VPN",
            routingDnsPreferenceLabel(RoutingDnsMode.TUNNEL, RoutingGroupActionKind.DIRECT, false),
        )
    }

    @Test
    fun `summary counts all selector types including remote lists and ranges`() {
        val group = RoutingGroup(
            id = "group",
            name = "Group",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(
                ruleSets = listOf("geoip:telegram"),
                remoteRuleSets = listOf(RemoteRuleSet("remote", "https://example.org/rules.srs", RuleSetKind.DOMAIN)),
                domains = listOf("example.org"),
                domainSuffixes = listOf("example.net"),
                domainKeywords = listOf("example"),
                domainRegexes = listOf("example.*"),
                ipCidrs = listOf("192.0.2.0/24"),
                ports = listOf(443),
                portRanges = listOf("1000:2000"),
                processNames = listOf("browser"),
                processPaths = listOf("/usr/bin/browser"),
                userIds = listOf(1000),
                networks = listOf(RoutingNetwork.TCP),
                protocols = listOf("tls"),
            ),
        )
        assertEquals(
            "sets: 2, domains: 4, subnets: 1, ports: 2, processes: 2, uids: 1, protocols: 2",
            routingGroupSourceSummary(group) { it },
        )
        assertEquals("пусто", routingGroupSourceSummary(group.copy(enabled = false, sources = RoutingGroupSources())))
    }
}
