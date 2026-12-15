package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopAppMode

class DesktopSettingsAppearanceValueTest {
    @Test
    fun `appearance preserves callback values in data class copy and destructuring`() {
        val appModeChanges = mutableListOf<DesktopAppMode>()
        val appModeCallback: (DesktopAppMode) -> Unit = { appModeChanges += it }
        val appearance = DesktopSettingsAppearance(
            appMode = DesktopAppMode.EXPERT,
            onAppModeSelected = appModeCallback,
            languageTag = "de",
        )

        val copied = appearance.copy()
        val appMode = copied.component1()
        val appModeSelected = copied.component2()
        val languageTag = copied.component3()
        appModeSelected(DesktopAppMode.SIMPLE)

        assertEquals(appearance, copied)
        assertEquals(appearance.hashCode(), copied.hashCode())
        assertEquals(appearance, appearance)
        assertNotEquals(appearance, copied.copy(appMode = DesktopAppMode.SIMPLE))
        assertNotEquals(appearance, copied.copy(languageTag = null))
        assertNotEquals(appearance, copied.copy(onAppModeSelected = {}))
        assertEquals(DesktopAppMode.EXPERT, appMode)
        assertEquals("de", languageTag)
        assertSame(appModeCallback, appModeSelected)
        assertEquals(listOf(DesktopAppMode.SIMPLE), appModeChanges)
        assertTrue(copied.toString().contains("languageTag=de"))
        assertNull(DesktopSettingsAppearance(DesktopAppMode.SIMPLE, {}).languageTag)
    }
}
