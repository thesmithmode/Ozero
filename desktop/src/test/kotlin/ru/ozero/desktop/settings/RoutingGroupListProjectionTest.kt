package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routing.RoutingGroupListProjection
import ru.ozero.shared.routing.RoutingGroupListVisibility
import ru.ozero.shared.routingui.RemoteRuleSet
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupOps
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RuleSetKind

class RoutingGroupListProjectionTest {
    private val first = RoutingGroup(
        "first",
        "Работа",
        true,
        RoutingGroupAction.Auto,
        RoutingGroupSources(domains = listOf("corp.example"), processNames = listOf("office.exe")),
    )
    private val hidden = RoutingGroup(
        "hidden",
        "Фильтр",
        false,
        RoutingGroupAction.Block,
        RoutingGroupSources(ruleSets = listOf("geosite:category-ads")),
    )
    private val last = RoutingGroup(
        "last",
        "Видео",
        true,
        RoutingGroupAction.Direct,
        RoutingGroupSources(
            remoteRuleSets = listOf(RemoteRuleSet("video", "https://example.com/video.srs", RuleSetKind.DOMAIN)),
        ),
    )
    private val config = RoutingConfig(groups = listOf(first, hidden, last))

    @Test
    fun `search finds sources and keeps original priority without permitting moves`() {
        val queries = mapOf(
            "РАБОТА" to first,
            "corp.example" to first,
            "OFFICE.EXE" to first,
            "category-ads" to hidden,
            "Реклама" to hidden,
            "video.srs" to last,
        )
        queries.forEach { (query, expected) ->
            val item = RoutingGroupListProjection.items(config.groups, query, emptySet()).single()
            assertEquals(expected, item.group)
            assertEquals(config.groups.indexOf(expected), item.index)
            assertTrue(item.showDetails)
            assertFalse(item.canMoveUp)
            assertFalse(item.canMoveDown)
        }
        assertEquals(listOf(first, hidden, last), config.groups)
    }

    @Test
    fun `collapsed groups remain in policy order and operations use their real ids`() {
        val items = RoutingGroupListProjection.items(config.groups, "", emptySet())
        assertEquals(listOf(first, hidden, last), items.map { it.group })
        assertEquals(listOf(true, false, true), items.map { it.showDetails })
        assertTrue(items[1].canMoveUp && items[1].canMoveDown)
        assertTrue(RoutingGroupListProjection.items(config.groups, "", setOf(hidden.id))[1].showDetails)

        val moved = RoutingGroupOps.move(config, last.id, -1)
        assertEquals(listOf(first, last, hidden), moved.groups)
        val enabled = RoutingGroupOps.setEnabled(moved, hidden.id, true)
        assertTrue(enabled.groups.last().enabled)
        val removed = RoutingGroupOps.remove(enabled, first.id)
        assertEquals(listOf(last.id, hidden.id), removed.groups.map { it.id })
        assertEquals(listOf(first, hidden, last), config.groups)
    }

    @Test
    fun `empty results and whitespace search leave policy untouched`() {
        assertTrue(RoutingGroupListProjection.items(config.groups, "missing", emptySet()).isEmpty())
        val items = RoutingGroupListProjection.items(config.groups, "  ", emptySet())
        assertFalse(items.first().canMoveUp)
        assertFalse(items.last().canMoveDown)
        assertEquals(listOf(first, hidden, last), config.groups)
    }

    @Test
    fun `adding a group clears search and expands it while removal prunes expansion`() {
        val visibility = RoutingGroupListVisibility(
            knownIds = config.groups.map { it.id }.toSet(),
            query = "corp",
            expanded = setOf(hidden.id),
        )
        val (updated, added) = RoutingGroupOps.addGroup(config)
        val shown = visibility.withGroups(updated.groups)
        assertEquals("", shown.query)
        assertEquals(setOf(hidden.id, added.id), shown.expanded)
        assertTrue(RoutingGroupListProjection.items(updated.groups, shown.query, shown.expanded).last().showDetails)
        val removed = shown.withGroups(RoutingGroupOps.remove(updated, hidden.id).groups)
        assertEquals(setOf(added.id), removed.expanded)
        assertEquals("corp", visibility.withGroups(config.groups.reversed()).query)
    }
}
