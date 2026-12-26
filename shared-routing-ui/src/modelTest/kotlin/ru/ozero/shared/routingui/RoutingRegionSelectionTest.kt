package ru.ozero.shared.routingui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RoutingRegionSelectionTest {
    @Test
    fun `untouched Russia preset gets Auto fallback when selecting a Linux region`() {
        val preset = RoutingPresets.russia()

        val selected = RoutingRegionSelection.select(preset, "CA", directAllowed = true)

        assertEquals(RoutingGroupAction.Auto, selected.finalAction)
        assertEquals(preset.groups, selected.groups.dropLast(1))
        assertEquals(RoutingGroupAction.Direct, selected.groups.last().action)
    }

    @Test
    fun `Russia uses bundled GeoIP and domain lists with direct routing`() {
        val config = RoutingRegionSelection.select(RoutingConfig(), "RU", directAllowed = true)

        val group = config.groups.single()
        assertEquals("region-auto-ru", group.id)
        assertEquals(RoutingGroupAction.Direct, group.action)
        assertEquals(listOf("geoip:ru", "geosite:category-ru"), group.sources.ruleSets)
        assertTrue(group.sources.remoteRuleSets.isEmpty())
        assertEquals("ru", RoutingRegionSelection.selectedCountry(config))
    }

    @Test
    fun `other selected countries use the verified Loyalsoldier GeoIP source`() {
        val config = RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = true)

        val source = config.groups.single().sources.remoteRuleSets.single()
        assertEquals("region-geoip-ca", source.id)
        assertEquals("https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/ca.srs", source.url)
        assertEquals(RuleSetKind.IP, source.kind)
        assertTrue(config.groups.single().sources.domains.isEmpty())
    }

    @Test
    fun `China and Iran add their pinned country-specific domain rule-sets`() {
        val china = RoutingRegionSelection.select(RoutingConfig(), "CN", directAllowed = true)
        val iran = RoutingRegionSelection.select(RoutingConfig(), "IR", directAllowed = true)
        val chinaRules = china.groups.single().sources.remoteRuleSets
        val iranRules = iran.groups.single().sources.remoteRuleSets
        val chinaDomain = chinaRules.single { it.kind == RuleSetKind.DOMAIN }
        val iranDomain = iranRules.single { it.kind == RuleSetKind.DOMAIN }

        assertEquals("region-geosite-cn", chinaDomain.id)
        assertEquals(
            "https://raw.githubusercontent.com/MetaCubeX/meta-rules-dat/" +
                "96515f9ae379c7d22e6a0c6d09ce1c744dc73968/geo/geosite/cn.srs",
            chinaDomain.url,
        )
        assertEquals("region-geosite-ir", iranDomain.id)
        assertTrue(iranDomain.url.endsWith("/geo/geosite/category-ir.srs"))
        assertEquals(2, chinaRules.size)
        assertEquals(2, iranRules.size)
    }

    @Test
    fun `GeoIP-only imported China and Iran groups remain untouched as custom groups`() {
        for (code in listOf("cn", "ir")) {
            val imported = RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        id = "region-auto-$code",
                        name = "Imported ${code.uppercase()} rules",
                        enabled = true,
                        action = RoutingGroupAction.Direct,
                        sources = RoutingGroupSources(
                            remoteRuleSets = listOf(
                                RemoteRuleSet(
                                    id = "region-geoip-$code",
                                    url = "https://raw.githubusercontent.com/Loyalsoldier/geoip/release/srs/$code.srs",
                                    kind = RuleSetKind.IP,
                                ),
                            ),
                        ),
                    ),
                ),
            )

            val result = RoutingRegionSelection.prepare(imported, code.uppercase(), directAllowed = true)
            assertEquals(null, RoutingRegionSelection.selectedCountry(imported))
            assertEquals(imported, result.config)
            assertTrue(result.error.orEmpty().contains("region ID"))
        }
    }

    @Test
    fun `Windows routes region matches through the current engine without enabling Direct`() {
        val config = RoutingRegionSelection.select(RoutingConfig(), "US", directAllowed = false)

        assertEquals(RoutingGroupAction.Auto, config.groups.single().action)
        assertTrue(config.groups.single().enabled)
        assertFalse(config.groups.single().action.kind == RoutingGroupActionKind.DIRECT)
    }

    @Test
    fun `switch replaces an untouched region group and retains edited rules`() {
        val untouched = RoutingRegionSelection.select(RoutingConfig(), "us", directAllowed = true)
        val next = RoutingRegionSelection.select(untouched, "de", directAllowed = true)
        assertEquals(listOf("region-auto-de"), next.groups.map { it.id })

        val edited = untouched.copy(
            groups = untouched.groups.map { group ->
                group.copy(
                    name = "My US rules",
                    sources = group.sources.copy(domainSuffixes = listOf("example.us")),
                )
            },
        )
        val withCustom = RoutingRegionSelection.select(edited, "de", directAllowed = true)
        assertEquals(listOf("region-auto-us", "region-auto-de"), withCustom.groups.map { it.id })
        assertEquals("My US rules", withCustom.groups.first().name)
        assertEquals(listOf("example.us"), withCustom.groups.first().sources.domainSuffixes)
        val afterClear = RoutingRegionSelection.select(edited, null, directAllowed = true)
        assertEquals(edited.groups.single(), afterClear.groups.single())
    }

    @Test
    fun `clearing removes only an untouched generated region group`() {
        val config = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "custom", "Custom", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("private.example")),
                ),
            ),
        )
        val selected = RoutingRegionSelection.select(config, "ru", directAllowed = true)
        val cleared = RoutingRegionSelection.select(selected, null, directAllowed = true)

        assertEquals(listOf("custom"), cleared.groups.map { it.id })
        assertEquals(config.groups.single(), cleared.groups.single())
    }

    @Test
    fun `manually edited region group is not treated as selected preset`() {
        val generated = RoutingRegionSelection.select(RoutingConfig(), "CA", directAllowed = true)
        val edited = generated.copy(groups = generated.groups.map { it.copy(name = "My CA rule") })

        assertEquals(null, RoutingRegionSelection.selectedCountry(edited))
        assertEquals(edited, RoutingRegionSelection.select(edited, null, directAllowed = true))
    }

    @Test
    fun `selection reports group capacity and remote ID conflicts without throwing`() {
        val full = RoutingConfig(
            groups = List(RoutingModelRules.MAX_GROUPS) { index ->
                RoutingGroup(
                    "custom-$index", "Custom $index", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("host-$index.example")),
                )
            },
        )
        val atCapacity = RoutingRegionSelection.prepare(full, "US", directAllowed = true)
        assertEquals(full, atCapacity.config)
        assertTrue(atCapacity.error.orEmpty().contains("room"))

        val conflictingRemote = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "existing", "Existing", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(
                        remoteRuleSets = listOf(
                            RemoteRuleSet(
                                "region-geoip-ca", "https://example.org/custom.srs", RuleSetKind.IP,
                            ),
                        ),
                    ),
                ),
            ),
        )
        val conflict = RoutingRegionSelection.prepare(conflictingRemote, "CA", directAllowed = true)
        assertEquals(conflictingRemote, conflict.config)
        assertTrue(conflict.error.orEmpty().contains("region-geoip-ca"))

        val conflictingGroup = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "region-auto-us", "User group", true, RoutingGroupAction.Block,
                    RoutingGroupSources(domains = listOf("private.example")),
                ),
                RoutingRegionSelection.select(RoutingConfig(), "RU", directAllowed = false).groups.single(),
            ),
        )
        val groupConflict = RoutingRegionSelection.prepare(conflictingGroup, "US", directAllowed = false)
        assertEquals(conflictingGroup, groupConflict.config)
        assertTrue(groupConflict.error.orEmpty().contains("region ID"))
    }
}
