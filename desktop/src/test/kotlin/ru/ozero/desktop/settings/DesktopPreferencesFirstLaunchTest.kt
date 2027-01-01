package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopPreferencesFirstLaunchTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `first edit persists after both startup paths with no settings directory`() {
        for (migrate in listOf(false, true)) {
            val settingsDirectory = directory.resolve("startup-$migrate")
            val file = settingsDirectory.resolve("preferences.properties")
            assertFalse(Files.exists(settingsDirectory))
            assertFalse(Files.exists(file))
            val store = DesktopPreferencesStore(file)
            val initial = if (migrate) store.loadMigratingLegacySetup { false } else store.loadForStartup()
            assertEquals(DesktopUserPreferences(), initial)
            val edited = initial.copy(languageTag = "en")
            store.save(edited)
            assertTrue(Files.isRegularFile(file))
            val reopened = DesktopPreferencesStore(file)
            val restored = if (migrate) reopened.loadMigratingLegacySetup { false } else reopened.loadForStartup()
            assertEquals(edited, restored)
        }
    }
}
