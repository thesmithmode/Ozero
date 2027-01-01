package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopPreferencesPortablePolicyTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `individually configured fields round trip without reviving the earlier selection`() {
        val source = DesktopPreferencesStore(directory.resolve("source.properties"))
        val target = DesktopPreferencesStore(directory.resolve("target.properties"))
        val backup = directory.resolve("portable.properties")
        val defaults = DesktopUserPreferences()
        val cases = listOf(
            defaults.copy(singboxAutoGroupId = "custom-group"),
            defaults.copy(singboxPinnedProfileId = "custom-profile"),
            defaults.copy(singboxExcludedCountriesByGroup = mapOf("custom-group" to setOf("US", "GB"))),
            defaults.copy(lastEngineId = "singbox", selectedServerId = "earlier", singboxSelectionId = null),
        )
        for (expected in cases) {
            source.save(expected)
            source.exportBackup(backup)
            target.save(defaults.copy(singboxSelectionId = "previously-selected"))
            assertEquals(expected, target.importBackup(backup))
            assertEquals(expected, DesktopPreferencesStore(directory.resolve("target.properties")).load())
        }
    }

    @Test
    fun `the maximum portable group map survives separate stores and an oversized map leaves settings intact`() {
        val groups = (1..1000).associate { "g$it" to emptySet<String>() }
        val expected = DesktopUserPreferences(singboxExcludedCountriesByGroup = groups)
        val live = directory.resolve("settings.properties")
        val backup = directory.resolve("portable.properties")
        val store = DesktopPreferencesStore(live)
        store.exportBackup(backup, expected)
        assertEquals(expected, store.importBackup(backup))
        val before = Files.readAllBytes(live)
        val props = readProperties(backup)
        val exclusions = JSONObject(props.getProperty("singboxExcludedCountries")).put("one-extra", "")
        props.setProperty("singboxExcludedCountries", exclusions.toString())
        Files.newOutputStream(backup).use { props.store(it, null) }
        assertTrue(Files.size(backup) < 16 * 1024, "the map bound, not the file-size bound, should reject the backup")
        assertThrows(IOException::class.java) { store.importBackup(backup) }
        assertArrayEquals(before, Files.readAllBytes(live))
    }

    @Test
    fun `invalid profile identities and country lists cannot replace the live selection`() {
        val live = directory.resolve("settings.properties")
        val backup = directory.resolve("portable.properties")
        val store = DesktopPreferencesStore(live)
        val current = DesktopUserPreferences(languageTag = "de", singboxSelectionId = "keep")
        store.save(current)
        store.exportBackup(backup)
        val original = readProperties(backup)
        val before = Files.readAllBytes(live)
        val invalid = listOf(
            "singboxSelectionId" to "bad id",
            "singboxAutoGroupId" to "bad id",
            "singboxPinnedProfileId" to "bad id",
            "singboxExcludedCountries" to JSONObject().put("bad group", "US").toString(),
            "singboxExcludedCountries" to JSONObject().put("group", 7).toString(),
            "singboxExcludedCountries" to JSONObject().put("group", "DE,DE").toString(),
            "singboxExcludedCountries" to JSONObject().put("group", "de").toString(),
            "singboxExcludedCountries" to JSONObject().put("group", List(251) { "DE" }.joinToString(",")).toString(),
        )
        for ((key, invalidValue) in invalid) {
            val edited = Properties().apply {
                putAll(original)
                setProperty(key, invalidValue)
            }
            Files.newOutputStream(backup).use { edited.store(it, null) }
            assertThrows(IOException::class.java) { store.importBackup(backup) }
            assertArrayEquals(before, Files.readAllBytes(live), key)
            assertEquals(current, store.load(), key)
        }
    }

    private fun readProperties(file: Path) = Properties().also { props ->
        Files.newInputStream(file).use(props::load)
    }
}
