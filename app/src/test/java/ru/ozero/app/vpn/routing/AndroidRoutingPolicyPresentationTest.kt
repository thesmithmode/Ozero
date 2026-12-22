package ru.ozero.app.vpn.routing

import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.routingGroupSourceSummary
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork
import ru.ozero.shared.routingui.RuleSetKind
import kotlin.test.assertEquals

class AndroidRoutingPolicyPresentationTest {
    @Test
    fun `group summary reports every selector and an empty group in Russian`() {
        val group = RoutingGroup(
            id = "apps",
            name = "Apps",
            enabled = true,
            action = RoutingGroupAction.Auto,
            sources = RoutingGroupSources(
                remoteRuleSets = listOf(RemoteRuleSet("remote", "https://example.org/rules.srs", RuleSetKind.DOMAIN)),
                domains = listOf("example.org"),
                ipCidrs = listOf("192.0.2.0/24"),
                ports = listOf(443),
                processNames = listOf("org.example.app"),
                userIds = listOf(1000),
                networks = listOf(RoutingNetwork.TCP),
            ),
        )
        assertEquals(
            "списков: 1, доменов: 1, подсетей: 1, портов: 1, " +
                "процессов: 1, UID: 1, протоколов: 1",
            routingGroupSourceSummary(group),
        )
        assertEquals("пусто", routingGroupSourceSummary(group.copy(enabled = false, sources = RoutingGroupSources())))
    }
}
