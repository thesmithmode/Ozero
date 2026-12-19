package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSettingsAppearanceValueTest {
    @Test
    fun `appearance preserves language in data class copy and destructuring`() {
        val appearance = DesktopSettingsAppearance(languageTag = "de")
        val copied = appearance.copy()
        val (languageTag) = copied

        assertEquals(appearance, copied)
        assertEquals(appearance.hashCode(), copied.hashCode())
        assertNotEquals(appearance, copied.copy(languageTag = null))
        assertEquals("de", languageTag)
        assertTrue(copied.toString().contains("languageTag=de"))
        assertNull(DesktopSettingsAppearance().languageTag)
    }
}
