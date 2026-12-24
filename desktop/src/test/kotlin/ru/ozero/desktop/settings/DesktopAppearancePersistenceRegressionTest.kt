package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class DesktopAppearancePersistenceRegressionTest {
    @TempDir
    lateinit var home: Path

    @Test
    fun `returning to system language preserves unrelated settings across a fresh store`() {
        val file = home.resolve("preferences.properties")
        val initial = DesktopUserPreferences(
            languageTag = "ja", colorMode = DesktopColorMode.LIGHT, lastTabId = "settings",
        )
        DesktopPreferencesStore(file).save(initial)

        val explicit = DesktopPreferencesStore(file).load()
        assertEquals(initial, explicit)
        assertEquals("ja", DesktopStrings.resolveTag(explicit.languageTag, Locale.GERMANY))
        assertEquals("言語", DesktopStrings.get("settings_language_title", "ja"))

        DesktopPreferencesStore(file).save(explicit.copy(languageTag = null))
        val restored = DesktopPreferencesStore(file).load()
        assertEquals(initial.copy(languageTag = null), restored)
        assertFalse(Files.readString(file).contains("languageTag="))
        val currentLanguage = DesktopStrings.resolveTag(restored.languageTag, Locale.GERMANY)
        assertEquals("de", currentLanguage)
        assertEquals("Netzwerk", DesktopStrings.get("settings_section_network", currentLanguage))
        assertEquals("en", DesktopStrings.resolveTag(restored.languageTag, Locale.UK))
    }

    @Test
    fun `invalid old appearance values recover independently without rewriting saved settings`() {
        val file = home.resolve("preferences.properties")
        val stored = "languageTag=bad_tag!\ncolorMode=UNKNOWN\nlastTabId=settings\n"
        Files.writeString(file, stored)

        val recovered = DesktopPreferencesStore(file).load()
        assertNull(recovered.languageTag)
        assertEquals(DesktopColorMode.DARK, recovered.colorMode)
        assertEquals("settings", recovered.lastTabId)
        assertEquals(stored, Files.readString(file))
        assertEquals("fr", DesktopStrings.resolveTag(recovered.languageTag, Locale.FRANCE))
    }

    @Test
    fun `Indonesian partial translations retain available resources and fall back for missing labels`() {
        val tag = DesktopStrings.resolveTag("id", Locale.US)
        assertEquals("id", tag)
        assertEquals("Wilayah", DesktopStrings.get("opera_region", tag))
        assertEquals("Язык", DesktopStrings.get("settings_language_title", tag))
        assertEquals(
            "Traffic counters are available for 2 of 4 sessions. " +
                "The runtime provided no data for the others, so they are excluded from totals.",
            DesktopStrings.get("desktop_stats_partial_measured", tag, 2, 4),
        )
        assertEquals(
            "4 个会话中有 2 个提供流量计数。其余会话无运行时数据，因此不计入总量。",
            DesktopStrings.get("desktop_stats_partial_measured", "zh-CN", 2, 4),
        )
    }

    @Test
    fun `restoring a missing appearance file is idempotent and restores exact previous bytes`() {
        val file = home.resolve("preferences.properties")
        val store = DesktopPreferencesStore(file)
        assertNull(store.snapshot())
        store.restoreSnapshot(null)
        assertFalse(Files.exists(file))

        val original = DesktopUserPreferences(languageTag = "de", colorMode = DesktopColorMode.SYSTEM)
        store.save(original)
        val bytes = checkNotNull(store.snapshot())
        store.restoreSnapshot(null)
        assertFalse(Files.exists(file))
        store.restoreSnapshot(bytes)
        assertEquals(original, DesktopPreferencesStore(file).load())
        assertArrayEquals(bytes, Files.readAllBytes(file))
    }

    @Test
    fun `package version takes precedence and blank launcher metadata falls back to application metadata`() {
        val key = "jpackage.app-version"
        val original = System.getProperty(key)
        try {
            System.setProperty(key, "9.8.7-fixture")
            assertEquals("9.8.7-fixture", desktopAppVersionName())

            System.clearProperty(key)
            val fallback = desktopAppVersionName()
            assertFalse(fallback.isBlank())
            System.setProperty(key, "   ")
            assertEquals(fallback, desktopAppVersionName())
        } finally {
            if (original == null) System.clearProperty(key) else System.setProperty(key, original)
        }
    }
}
