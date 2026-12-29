package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

class DesktopPreferenceMessagesTest {
    @Test
    fun `unknown registration failures disclose no system details`() {
        val error = "Access denied: ${fixturePosixPath(".config", "autostart", "ozero.desktop")}"
        for (operation in listOf("desktop_login_enable", "desktop_login_disable", "desktop_login_save")) {
            assertEquals(operation, loginMessageKey(error, operation))
            assertEquals(operation, loginMessageKey(null, operation))
        }
    }

    @Test
    fun `preference messages have a direct translation for each selected language`() {
        val keys = setOf(
            "desktop_pref_language", "desktop_pref_auto_order", "desktop_pref_opera_auto", "desktop_pref_opera",
            "desktop_pref_ur_mode", "desktop_pref_ur_region", "ur_mode_save_failed", "ur_location_save_failed",
            "desktop_pref_probe", "desktop_pref_byedpi_load", "desktop_pref_byedpi_save",
            "desktop_login_save", "desktop_login_enable", "desktop_login_disable", "desktop_login_retry",
            "desktop_login_changed", "desktop_login_changed_auto", "desktop_login_restore", "desktop_login_intent",
            "desktop_login_mismatch", "desktop_login_package", "desktop_login_platform", "desktop_login_windows",
            "desktop_login_xdg_exists", "desktop_login_xdg_unmanaged",
        )
        val tags = setOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        assertEquals(tags, DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).toSet())
        tags.forEach { tag ->
            keys.forEach { key ->
                val value = DesktopStrings.getExact(key, tag)
                assertEquals(value, DesktopStrings.get(key, tag), "$tag: $key")
                if (tag != "ru") assertNotEquals(DesktopStrings.get(key, "ru"), value, "$tag: $key")
            }
        }
    }
}
