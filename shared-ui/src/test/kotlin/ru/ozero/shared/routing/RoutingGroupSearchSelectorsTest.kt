package ru.ozero.shared.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingNetwork

class RoutingGroupSearchSelectorsTest {
    @Test
    fun `search finds every selector type while preserving actual priority and preventing moves`() {
        val source = RoutingGroupSources(
            domains = listOf("exact.example"),
            domainSuffixes = listOf("suffix.example"),
            domainKeywords = listOf("keyword"),
            domainRegexes = listOf("^regex"),
            ipCidrs = listOf("192.0.2.0/24"),
            ports = listOf(443),
            portRanges = listOf("1000:2000"),
            networks = listOf(RoutingNetwork.UDP),
            protocols = listOf("tls"),
            processNames = listOf("browser"),
            processPaths = listOf("/usr/bin/browser"),
            userIds = listOf(12345),
        )
        val target = RoutingGroup("target-id", "Target", false, RoutingGroupAction.Block, source)
        val other = RoutingGroup(
            "other", "Other", true, RoutingGroupAction.Auto, RoutingGroupSources(domains = listOf("other.test")),
        )
        val groups = listOf(other, target)
        val queries = listOf(
            "target-id", " TARGET ", "exact.example", "suffix.example", "keyword", "^regex",
            "192.0.2.0/24", "443", "1000:2000", "UDP", "TLS", "browser", "/usr/bin/browser", "12345",
        )
        for (query in queries) {
            val item = RoutingGroupListProjection.items(groups, query, emptySet()).single()
            assertEquals(target, item.group, query)
            assertEquals(1, item.index, query)
            assertTrue(item.showDetails, query)
            assertFalse(item.canMoveUp, query)
            assertFalse(item.canMoveDown, query)
        }
        val unfiltered = RoutingGroupListProjection.items(groups, "", emptySet())
        assertFalse(unfiltered.last().showDetails)
        assertTrue(unfiltered.last().canMoveUp)
        assertEquals(groups, unfiltered.map { it.group })
    }
}
