package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.settings.CyberportalCatalog
import ru.ozero.enginescore.settings.CyberportalPack

internal class DesktopProviderIsolationTest {
    @Test
    fun `same names across providers preserve flags profiles and deleted presets`() {
        val presets = DesktopSingboxPresets.groups
        assertEquals(9, presets.size)
        val packs = presets.mapIndexed { index, preset ->
            val id = "CP-" + (index + 1).toString().padStart(3, '0')
            CyberportalPack(id, preset.name, "${CyberportalCatalog.ORIGIN}/$id")
        }
        val bundled = DesktopSingboxPresets.seedMissing(emptyList())
        assertEquals(presets.map { DesktopSingboxPresets.presetKey(it) }, bundled.map { it.builtinPresetKey })
        val catalog = DesktopCyberportalCatalog()
        val imported = catalog.merge(bundled, packs)
        assertEquals(18, imported.size)
        assertEquals(bundled, imported.take(9))
        assertEquals(packs.map { it.url }, imported.drop(9).map { it.url })
        assertEquals(presets.map { it.name }, imported.drop(9).map { it.name })
        imported.drop(9).forEach { assertNull(it.builtinPresetKey) }

        val chosen = imported.mapIndexed { index, group ->
            group.copy(
                autoUpdate = false,
                userOrder = 17 - index,
                profiles = listOf(DesktopSubscriptionProfile("node-$index", "Node", "{}")),
            )
        }
        assertEquals(chosen, catalog.merge(chosen, packs))
        assertEquals(chosen, DesktopSingboxPresets.seedMissing(chosen))
        val removedKey = requireNotNull(chosen.first().builtinPresetKey)
        val afterRemoval = chosen.drop(1)
        assertEquals(
            afterRemoval, DesktopSingboxPresets.seedMissing(afterRemoval, previouslyAddedKeys = setOf(removedKey)),
        )
        assertEquals(afterRemoval, catalog.merge(afterRemoval, packs))
    }
}
