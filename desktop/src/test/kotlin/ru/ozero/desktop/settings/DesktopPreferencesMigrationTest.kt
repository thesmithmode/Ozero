package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.prefs.Preferences

class DesktopPreferencesMigrationTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun legacyFileModesAreIgnoredWithoutLosingPreferencesOrPendingOnboarding() {
        for (mode in listOf("SIMPLE", "EXPERT", "UNKNOWN")) {
            val file = temporaryDirectory.resolve("mode-$mode.properties")
            Files.writeString(
                file,
                "appMode=$mode\nlanguageTag=en\nautoConnect=true\n" +
                    "urNetworkTermsAccepted=true\nonboardingPending=true\n",
            )
            val store = DesktopPreferencesStore(file)
            val loaded = store.loadMigratingLegacySetup()
            assertEquals(
                DesktopUserPreferences(languageTag = "en", autoConnect = true, urNetworkTermsAccepted = true),
                loaded,
            )
            assertEquals(mode, readProperties(file).getProperty("appMode"))
            store.save(loaded, onboardingPending = true)
            assertFalse(readProperties(file).containsKey("appMode"))
            assertTrue(store.onboardingPending())
            assertEquals(loaded, store.load())
        }
    }

    @Test
    fun malformedExistingPreferencesDoNotStartLegacyMigration() {
        val settingsFile = temporaryDirectory.resolve("malformed-preferences.properties")
        val malformedContents = "languageTag=\\uZZZZ\n"
        Files.writeString(settingsFile, malformedContents)
        assertEquals(DesktopUserPreferences(), DesktopPreferencesStore(settingsFile).loadMigratingLegacySetup())
        assertEquals(malformedContents, Files.readString(settingsFile))
    }

    @Test
    fun legacyMarkerReadFailurePreservesLoadedPreferences() {
        val file = temporaryDirectory.resolve("unavailable-marker.properties")
        Files.writeString(file, "appMode=EXPERT\nlanguageTag=en\nautoConnect=true\nonboardingPending=true\n")
        val store = DesktopPreferencesStore(file)
        val expected = DesktopUserPreferences(languageTag = "en", autoConnect = true)
        val legacy = Preferences.userRoot().node("ru/ozero/desktop")
        val previous = legacy.get("app_mode", null)
        try {
            legacy.put("app_mode", "EXPERT")
            val loaded = store.loadMigratingLegacySetup { throw SecurityException("Unavailable") }
            assertEquals(expected, loaded)
            assertEquals("EXPERT", legacy.get("app_mode", null))
            assertTrue(store.onboardingPending())
            assertEquals("EXPERT", readProperties(file).getProperty("appMode"))
            store.save(loaded, onboardingPending = true)
            assertEquals(expected, store.load())
            assertTrue(store.onboardingPending())
            assertFalse(readProperties(file).containsKey("appMode"))
        } finally {
            if (previous == null) legacy.remove("app_mode") else legacy.put("app_mode", previous)
            runCatching { legacy.flush() }
        }
    }

    @Test
    fun legacyMarkerSurvivesFailedReplacement() {
        val legacy = Preferences.userRoot().node("ru/ozero/desktop")
        val previous = legacy.get("app_mode", null)
        val blockedParent = temporaryDirectory.resolve("not-a-directory")
        Files.writeString(blockedParent, "blocked")
        try {
            legacy.put("app_mode", "EXPERT")
            val store = DesktopPreferencesStore(blockedParent.resolve("settings.properties"))
            assertEquals(DesktopUserPreferences(), store.loadMigratingLegacySetup())
            assertTrue(DesktopPreferencesStore.hasLegacySetupMarker())
            assertEquals("EXPERT", legacy.get("app_mode", null))
        } finally {
            if (previous == null) legacy.remove("app_mode") else legacy.put("app_mode", previous)
            runCatching { legacy.flush() }
        }
    }

    @Test
    fun legacyBackupVersionsRequireTheirOriginalFields() {
        val backup = temporaryDirectory.resolve("legacy-backup.properties")
        val store = DesktopPreferencesStore(temporaryDirectory.resolve("settings.properties"))
        for (mode in listOf("SIMPLE", "EXPERT")) {
            Files.writeString(backup, "schemaVersion=2\nautoConnect=true\nappMode=$mode\nlanguageTag=en\n")
            assertEquals(DesktopUserPreferences(autoConnect = true, languageTag = "en"), store.importBackup(backup))
        }
        Files.writeString(backup, "schemaVersion=1\nautoConnect=true\n")
        assertTrue(store.importBackup(backup).autoConnect)
    }

    @Test
    fun legacyJavaMarkersCompleteSetupAndAreCleared() {
        val legacy = Preferences.userRoot().node("ru/ozero/desktop")
        val previous = legacy.get("app_mode", null)
        try {
            for (mode in listOf("SIMPLE", "EXPERT", "UNKNOWN")) {
                val file = temporaryDirectory.resolve("legacy-$mode.properties")
                legacy.put("app_mode", mode)
                assertTrue(DesktopPreferencesStore.hasLegacySetupMarker())
                val store = DesktopPreferencesStore(file)
                assertEquals(DesktopUserPreferences(), store.loadMigratingLegacySetup())
                assertTrue(Files.exists(file))
                assertFalse(store.onboardingPending())
                assertFalse(readProperties(file).containsKey("appMode"))
                assertFalse(DesktopPreferencesStore.hasLegacySetupMarker())
            }
            val file = temporaryDirectory.resolve("existing-mode.properties")
            val store = DesktopPreferencesStore(file)
            val expected = DesktopUserPreferences(languageTag = "en", ipv6Enabled = true)
            store.save(expected, onboardingPending = true)
            legacy.put("app_mode", "EXPERT")
            assertEquals(expected, store.loadMigratingLegacySetup())
            assertTrue(store.onboardingPending())
            assertFalse(DesktopPreferencesStore.hasLegacySetupMarker())
        } finally {
            if (previous == null) legacy.remove("app_mode") else legacy.put("app_mode", previous)
            runCatching { legacy.flush() }
        }
    }

    private fun readProperties(path: Path): Properties = Properties().also { properties ->
        Files.newInputStream(path).use { input -> properties.load(input) }
    }
}
