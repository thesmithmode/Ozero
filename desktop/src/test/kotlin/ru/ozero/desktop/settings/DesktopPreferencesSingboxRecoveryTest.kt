package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopPreferencesSingboxRecoveryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `explicit selection and imported empty country group survive independent local preference recovery`() {
        val path = directory.resolve("preferences.properties")
        val store = DesktopPreferencesStore(path)
        val original = DesktopUserPreferences(
            languageTag = "en",
            colorMode = DesktopColorMode.LIGHT,
            lastEngineId = "singbox",
            selectedServerId = "legacy-profile",
            singboxSelectionId = "current-profile",
            singboxAutoGroupId = "group-one",
            singboxPinnedProfileId = "current-profile",
            singboxExcludedCountriesByGroup = mapOf("group-one" to setOf("DE"), "empty-group" to emptySet()),
        )
        store.save(original)
        assertEquals(original, store.load(), "an empty country group from the Android backup is valid")
        val cases = listOf(
            Triple("singboxSelectionId", "bad id", original.copy(singboxSelectionId = null)),
            Triple("singboxAutoGroupId", "bad id", original.copy(singboxAutoGroupId = null)),
            Triple("singboxPinnedProfileId", "bad id", original.copy(singboxPinnedProfileId = null)),
            Triple("singboxExcludedCountries", "{", original.copy(singboxExcludedCountriesByGroup = emptyMap())),
        )
        for ((key, damaged, expected) in cases) {
            store.save(original)
            val properties = Properties().also { saved -> Files.newInputStream(path).use(saved::load) }
            properties.setProperty(key, damaged)
            Files.newOutputStream(path).use { properties.store(it, null) }
            val bytes = Files.readAllBytes(path)
            val recovered = store.load()
            assertEquals(expected, recovered, key)
            assertArrayEquals(bytes, Files.readAllBytes(path), "startup must not rewrite $key")
            store.save(recovered)
            assertEquals(expected, DesktopPreferencesStore(path).load(), "restart after correcting $key")
        }
    }
}
