package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopAppMode
import ru.ozero.desktop.settings.DesktopColorMode

class DesktopSettingsAppearanceValueTest {
    @Test
    fun `appearance preserves callback values in data class copy and destructuring`() {
        val appModeChanges = mutableListOf<DesktopAppMode>()
        val colorModeChanges = mutableListOf<DesktopColorMode>()
        val appModeCallback: (DesktopAppMode) -> Unit = { appModeChanges += it }
        val colorModeCallback: (DesktopColorMode) -> Unit = { colorModeChanges += it }
        val appearance = DesktopSettingsAppearance(
            appMode = DesktopAppMode.EXPERT,
            onAppModeSelected = appModeCallback,
            colorMode = DesktopColorMode.SYSTEM,
            colorModeSaveError = "save failed",
            onColorModeSelected = colorModeCallback,
        )

        val copied = appearance.copy()
        val appMode = copied.component1()
        val appModeSelected = copied.component2()
        val colorMode = copied.component3()
        val saveError = copied.component4()
        val colorModeSelected = copied.component5()
        appModeSelected(DesktopAppMode.SIMPLE)
        colorModeSelected(DesktopColorMode.DARK)

        assertEquals(appearance, copied)
        assertEquals(appearance.hashCode(), copied.hashCode())
        assertEquals(appearance, appearance)
        assertNotEquals(appearance, copied.copy(appMode = DesktopAppMode.SIMPLE))
        assertNotEquals(appearance, copied.copy(colorMode = DesktopColorMode.DARK))
        assertNotEquals(appearance, copied.copy(colorModeSaveError = null))
        assertNotEquals(appearance, copied.copy(onAppModeSelected = {}))
        assertNotEquals(appearance, copied.copy(onColorModeSelected = {}))
        assertEquals(DesktopAppMode.EXPERT, appMode)
        assertEquals(DesktopColorMode.SYSTEM, colorMode)
        assertEquals("save failed", saveError)
        assertSame(appModeCallback, appModeSelected)
        assertSame(colorModeCallback, colorModeSelected)
        assertEquals(listOf(DesktopAppMode.SIMPLE), appModeChanges)
        assertEquals(listOf(DesktopColorMode.DARK), colorModeChanges)
        assertTrue(copied.toString().contains("colorModeSaveError=save failed"))
    }
}
