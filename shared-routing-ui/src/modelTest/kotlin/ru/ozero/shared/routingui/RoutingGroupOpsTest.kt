package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class RoutingGroupOpsTest {
    private val src = RoutingGroupSources(domains = listOf("example.com"))

    @Test
    fun russiaPresetMatchesKaringLogic() {
        val preset = RoutingPresets.russia()
        assertEquals(RoutingGroupAction.Direct, preset.finalAction)
        assertTrue(preset.privateDirect)
        val byId = preset.groups.associateBy { it.id }
        assertFalse(byId.getValue("ru-ads").enabled)
        assertEquals(RoutingGroupAction.Block, byId.getValue("ru-ads").action)
        assertFalse(byId.getValue("ru-malware").enabled)
        listOf("ru-google", "ru-telegram", "ru-whatsapp", "ru-discord", "ru-blocked").forEach {
            assertTrue(byId.getValue(it).enabled, it)
            assertEquals(RoutingGroupAction.Auto, byId.getValue(it).action, it)
        }
        assertEquals(
            listOf("geosite:ru-blocked", "geoip:ru-blocked", "geoip:ru-blocked-community"),
            byId.getValue("ru-blocked").sources.ruleSets,
        )
        // Every list an enabled preset group needs ships in the package.
        preset.enabledGroups.flatMap { it.sources.ruleSets }.forEach {
            assertTrue(RuleSetCatalog.find(it)!!.bundled, it)
        }
        assertEquals(RoutingGroupAction.Auto, RoutingPresets.fullTunnel().finalAction)
        assertTrue(RoutingPresets.fullTunnel().groups.isEmpty())
    }

    @Test
    fun addGroupCreatesDisabledGroupWithoutPlaceholder() {
        val (config, group) = RoutingGroupOps.addGroup(RoutingConfig())
        assertEquals("group-1", group.id)
        assertEquals(RoutingGroupOps.NEW_GROUP_NAME, group.name)
        assertFalse(group.enabled)
        assertTrue(group.sources.isEmpty())
        assertTrue(group.sources.processNames.none { it.endsWith(".exe") })
        val (second, next) = RoutingGroupOps.addGroup(config)
        assertEquals("group-2", next.id)
        assertEquals(2, second.groups.size)
    }

    @Test
    fun setEnabledRefusesEmptyGroupsAndUnknownIds() {
        val (config, group) = RoutingGroupOps.addGroup(RoutingConfig())
        assertSame(config, RoutingGroupOps.setEnabled(config, group.id, true))
        assertSame(config, RoutingGroupOps.setEnabled(config, "missing", true))
        val filled = RoutingGroupOps.update(config, group.copy(sources = src))
        val enabled = RoutingGroupOps.setEnabled(filled, group.id, true)
        assertTrue(enabled.groups.single().enabled)
        assertFalse(RoutingGroupOps.setEnabled(enabled, group.id, false).groups.single().enabled)
    }

    @Test
    fun updateRemoveAndMove() {
        val a = RoutingGroup("a", "A", true, RoutingGroupAction.Direct, src)
        val b = RoutingGroup("b", "B", true, RoutingGroupAction.Block, src)
        val c = RoutingGroup("c", "C", true, RoutingGroupAction.Auto, src)
        val config = RoutingConfig(groups = listOf(a, b, c))
        assertFailsWith<IllegalArgumentException> { RoutingGroupOps.update(config, a.copy(id = "z")) }
        assertEquals("A2", RoutingGroupOps.update(config, a.copy(name = "A2")).groups.first().name)
        assertEquals(listOf("a", "c"), RoutingGroupOps.remove(config, "b").groups.map { it.id })
        assertEquals(listOf("b", "a", "c"), RoutingGroupOps.move(config, "a", 1).groups.map { it.id })
        assertEquals(listOf("a", "c", "b"), RoutingGroupOps.move(config, "c", -1).groups.map { it.id })
        assertSame(config, RoutingGroupOps.move(config, "a", -1))
        assertSame(config, RoutingGroupOps.move(config, "c", 1))
        assertSame(config, RoutingGroupOps.move(config, "zz", 1))
    }

    @Test
    fun lineAndPortParsing() {
        assertEquals(listOf("a", "b"), RoutingGroupOps.lines(" a\n\nb\na \n"))
        assertEquals(listOf(443, 53), RoutingGroupOps.parsePorts("443, 53\n443"))
        assertEquals(emptyList(), RoutingGroupOps.parsePorts(" "))
        assertNull(RoutingGroupOps.parsePorts("443, x"))
        assertNull(RoutingGroupOps.parsePorts("70000"))
    }

    @Test
    fun migrationFromV2KeepsOrderActionsAndAndSemantics() {
        val v2 = RoutingPolicyModel(
            defaultAction = RoutingPolicyTarget(RoutingPolicyActionKind.DIRECT),
            rules = listOf(
                RoutingPolicyRuleModel(
                    id = "low",
                    priority = 1,
                    domains = listOf("a.ru"),
                    action = RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK),
                ),
                RoutingPolicyRuleModel(
                    id = "high", priority = 9, processNames = listOf("curl"), domainSuffixes = listOf("b.com"),
                    ipCidrs = listOf("1.0.0.0/8"), processPaths = listOf("/bin/x"),
                    action = RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "warp"),
                ),
                RoutingPolicyRuleModel(id = "active", priority = 5, enabled = false, domains = listOf("c.ru")),
                RoutingPolicyRuleModel(
                    id = "placeholder",
                    priority = 0,
                    enabled = false,
                    processNames = listOf("ozero-new-rule.exe"),
                ),
            ),
        )
        val v3 = RoutingMigration.fromV2(v2) { it != "low" }
        assertEquals(listOf("high", "active", "low", "placeholder"), v3.groups.map { it.id })
        assertEquals(RoutingGroupAction.Direct, v3.finalAction)
        assertFalse(v3.privateDirect)
        val high = v3.groups[0]
        assertEquals(RoutingGroupAction.engine("warp"), high.action)
        assertEquals(listOf("curl"), high.sources.processNames)
        assertEquals(listOf("/bin/x"), high.sources.processPaths)
        assertEquals(listOf("b.com"), high.sources.domainSuffixes)
        assertEquals(listOf("1.0.0.0/8"), high.sources.ipCidrs)
        assertTrue(high.matchAll)
        assertEquals("high", high.name)
        assertEquals(RoutingGroupAction.Auto, v3.groups[1].action)
        assertFalse(v3.groups[1].enabled)
        assertEquals(RoutingGroupAction.Block, v3.groups[2].action)
        assertFalse(v3.groups[2].matchAll)
        val placeholder = v3.groups[3]
        assertTrue(placeholder.sources.isEmpty())
        assertFalse(placeholder.enabled)
    }

    @Test
    fun migrationMapsDefaultTargets() {
        with(RoutingMigration) {
            assertEquals(RoutingGroupAction.Auto, RoutingPolicyTarget().toV3())
            assertEquals(
                RoutingGroupAction.engine("x"),
                RoutingPolicyTarget(RoutingPolicyActionKind.ENGINE, "x").toV3(),
            )
            assertEquals(RoutingGroupAction.Block, RoutingPolicyTarget(RoutingPolicyActionKind.BLOCK).toV3())
        }
        assertEquals(RoutingGroupAction.Auto, RoutingMigration.fromV2(RoutingPolicyModel()).finalAction)
    }
}
