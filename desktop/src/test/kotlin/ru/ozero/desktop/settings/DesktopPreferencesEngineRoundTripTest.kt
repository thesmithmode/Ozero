package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopPreferencesEngineRoundTripTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `every selectable engine survives a restart and Auto clears the selection`() {
        val file = root.resolve("preferences.properties")
        val store = DesktopPreferencesStore(file)
        val priority = DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY.reversed()
        val base = DesktopUserPreferences(
            engineAutoPriority = priority,
            ipv6Enabled = true,
            autoConnect = true,
        )
        DESKTOP_SELECTABLE_ENGINE_IDS.forEach { id ->
            val selected = base.copy(manualEngineId = id)
            store.save(selected)
            assertEquals(selected, DesktopPreferencesStore(file).load(), id)
        }
        store.save(base)
        assertEquals(base, DesktopPreferencesStore(file).load())
    }

    @Test
    fun `invalid stored engine and priority fall back without losing unrelated preferences`() {
        val file = root.resolve("preferences.properties")
        Files.writeString(
            file,
            "manualEngineId=unknown\nengineAutoPriority=WARP,WARP\nipv6Enabled=true\n",
        )
        val loaded = DesktopPreferencesStore(file).load()
        assertEquals(null, loaded.manualEngineId)
        assertEquals(DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY, loaded.engineAutoPriority)
        assertEquals(true, loaded.ipv6Enabled)
    }

    @Test
    fun `invalid engine cannot be persisted through the preference model`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(manualEngineId = "unknown")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopUserPreferences(engineAutoPriority = listOf("WARP", "WARP"))
        }
    }
}
