package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopPresetIdentityRegressionTest {
    @Test
    fun `existing stable identity prevents an older bundled url from creating a duplicate`() {
        val preset = DesktopSingboxPresetGroup("Renamed", "https://old.example/sub", "provider", "one")
        val retained = DesktopSubscriptionGroup(
            id = "retained", name = "Current", url = "https://new.example/sub",
            builtinPresetKey = "builtin:provider:one",
            profiles = listOf(DesktopSubscriptionProfile("node", "Node", "{}")),
        )

        assertEquals(listOf(retained), DesktopSingboxPresets.seedMissing(listOf(retained), listOf(preset)))
        assertEquals(
            emptyList<DesktopSingboxPresetGroup>(),
            DesktopSingboxPresets.missing(listOf(retained), listOf(preset)),
        )
    }

    @Test
    fun `same name and id from another provider do not occupy a preset identity`() {
        val preset = DesktopSingboxPresetGroup("Same", "https://one.example/sub", "provider", "one")
        val other = DesktopSubscriptionGroup(
            id = "other", name = "Same", url = "https://other.example/sub",
            builtinPresetKey = "builtin:other:one",
        )

        assertEquals(listOf(preset), DesktopSingboxPresets.missing(listOf(other), listOf(preset)))
    }
}
