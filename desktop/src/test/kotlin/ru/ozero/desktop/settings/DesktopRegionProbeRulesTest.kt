package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.PROBE_HOSTS
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingModelRules
import ru.ozero.shared.routingui.RoutingRegionSelection

class DesktopRegionProbeRulesTest {
    private val before = RoutingGroup(
        "user-first", "User rule", true, RoutingGroupAction.Block,
        RoutingGroupSources(domains = listOf("example.org")),
    )

    @Test
    fun `explicit opt in inserts one editable group after existing user rules before region`() {
        for (country in listOf("RU", "CN", "DE", "US")) {
            val original = RoutingRegionSelection.select(RoutingConfig(groups = listOf(before)), country, true)
            assertEquals(DesktopRegionProbeRules.Status.AVAILABLE, DesktopRegionProbeRules.status(original))
            val chosen = checkNotNull(DesktopRegionProbeRules.change(original, true))
            assertEquals(original.groups.first(), chosen.groups.first())
            assertEquals(original.groups.last(), chosen.groups.last())
            val rule = chosen.groups[chosen.groups.lastIndex - 1]
            assertEquals(RoutingGroupAction.Auto, rule.action)
            assertEquals(PROBE_HOSTS, rule.sources.domains)
            assertTrue(rule.enabled)
            assertEquals(DesktopRegionProbeRules.Status.ENABLED, DesktopRegionProbeRules.status(chosen))
            assertEquals(original, DesktopRegionProbeRules.change(chosen, false))
        }
    }

    @Test
    fun `country change keeps consent and country removal deletes only untouched generated rule`() {
        val original = RoutingRegionSelection.select(RoutingConfig(), "RU", true)
        val selected = checkNotNull(DesktopRegionProbeRules.change(original, true))
        val changed = RoutingRegionSelection.prepare(selected, "DE", true).config
        val reconciled = DesktopRegionProbeRules.afterRegionChange(selected, changed)
        assertEquals(DesktopRegionProbeRules.Status.ENABLED, DesktopRegionProbeRules.status(reconciled))
        val removed = RoutingRegionSelection.prepare(reconciled, null, true).config
        assertTrue(DesktopRegionProbeRules.afterRegionChange(reconciled, removed).groups.isEmpty())
        val edited = selected.copy(
            groups = selected.groups.map {
                if (it.id == "desktop-region-probe") it.copy(name = "My edited rule") else it
            },
        )
        val noRegion = RoutingRegionSelection.prepare(edited, null, true).config
        assertEquals(noRegion, DesktopRegionProbeRules.afterRegionChange(edited, noRegion))
    }

    @Test
    fun `collision moved edited and full groups are never overwritten`() {
        val regional = RoutingRegionSelection.select(RoutingConfig(), "RU", true)
        val foreign = before.copy(id = "desktop-region-probe")
        val collision = regional.copy(groups = listOf(foreign) + regional.groups)
        assertEquals(DesktopRegionProbeRules.Status.CONFLICT, DesktopRegionProbeRules.status(collision))
        assertNull(DesktopRegionProbeRules.change(collision, true))
        assertEquals(foreign, collision.groups.first())
        val enabled = checkNotNull(DesktopRegionProbeRules.change(regional, true))
        val moved = enabled.copy(groups = enabled.groups.reversed())
        assertEquals(DesktopRegionProbeRules.Status.CONFLICT, DesktopRegionProbeRules.status(moved))
        assertNull(DesktopRegionProbeRules.change(moved, false))
        val fillers = (1 until RoutingModelRules.MAX_GROUPS).map { before.copy(id = "rule-$it") }
        val full = regional.copy(groups = fillers + regional.groups)
        assertEquals(DesktopRegionProbeRules.Status.FULL, DesktopRegionProbeRules.status(full))
        assertNull(DesktopRegionProbeRules.change(full, true))
        assertFalse(DesktopRegionProbeRules.change(regional, true) == regional)
    }
}
