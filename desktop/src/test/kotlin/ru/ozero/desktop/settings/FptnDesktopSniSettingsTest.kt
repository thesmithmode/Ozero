package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class FptnDesktopSniSettingsTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `SNI length limit applies after trimming and includes label separators`() {
        val label = "a".repeat(63)
        val longest = "$label.$label.$label." + "b".repeat(61)

        assertEquals(longest, DesktopFptnSniSettings.validate(" $longest "))
        assertNull(DesktopFptnSniSettings.validate(longest + "b"))
        assertNull(DesktopFptnSniSettings.validate("   "))
    }

    @Test
    fun `custom SNI survives reload and missing setting uses default`() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)

        assertEquals(DEFAULT_FPTN_SNI_DOMAIN, store.load().fptnSniDomain)
        val saved = DesktopFptnSniSettings.save(store, store.load(), "  edge.example  ")
        assertTrue(saved.preferences != null)

        assertEquals("edge.example", DesktopPreferencesStore(settingsFile).load().fptnSniDomain)
        assertTrue(Files.readString(settingsFile).contains("fptnSniDomain=edge.example"))
    }

    @Test
    fun `malformed persisted SNI falls back without erasing unrelated settings`() {
        val file = temporaryDirectory.resolve("preferences.properties")
        for (domain in listOf("edge..example", "edge-.example", "edge.-example", "${"a".repeat(64)}.example")) {
            Files.writeString(file, "languageTag=ru\nfptnSniDomain=$domain\n")

            val reloaded = DesktopPreferencesStore(file).load()

            assertEquals(DEFAULT_FPTN_SNI_DOMAIN, reloaded.fptnSniDomain, domain)
            assertEquals("ru", reloaded.languageTag)
            assertThrows(IllegalArgumentException::class.java) { reloaded.copy(fptnSniDomain = domain) }
        }
    }

    @Test
    fun `reset stores the default SNI value`() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)
        val custom = DesktopFptnSniSettings.save(store, store.load(), "edge.example")
        val current = requireNotNull(custom.preferences)

        val reset = DesktopFptnSniSettings.save(store, current, DEFAULT_FPTN_SNI_DOMAIN)

        assertEquals(DEFAULT_FPTN_SNI_DOMAIN, requireNotNull(reset.preferences).fptnSniDomain)
        assertEquals(DEFAULT_FPTN_SNI_DOMAIN, DesktopPreferencesStore(settingsFile).load().fptnSniDomain)
    }

    @Test
    fun `invalid SNI draft does not overwrite existing setting`() {
        val settingsFile = temporaryDirectory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(settingsFile)
        val custom = DesktopFptnSniSettings.save(store, store.load(), "edge.example")
        val current = requireNotNull(custom.preferences)
        val previousContents = Files.readString(settingsFile)

        val result = DesktopFptnSniSettings.save(store, current, "https://bad.example:443")

        assertNull(result.preferences)
        assertEquals(FptnSniSaveError.INVALID, result.error)
        assertEquals(previousContents, Files.readString(settingsFile))
        assertEquals("edge.example", store.load().fptnSniDomain)
    }

    @Test
    fun `SNI validation accepts hostnames and rejects malformed labels`() {
        assertEquals("edge-2.example", DesktopFptnSniSettings.validate("edge-2.example"))
        assertNull(DesktopFptnSniSettings.validate("-edge.example"))
        assertNull(DesktopFptnSniSettings.validate("edge..example"))
        assertNull(DesktopFptnSniSettings.validate("edge.example."))
        assertNull(DesktopFptnSniSettings.validate("edge.example:443"))
    }
}
