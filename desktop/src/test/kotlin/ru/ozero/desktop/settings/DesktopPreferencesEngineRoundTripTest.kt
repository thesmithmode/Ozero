package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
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
    fun `an unreadable reconnect or probe setting recovers without resetting its neighbors`() {
        val file = root.resolve("preferences.properties")
        val store = DesktopPreferencesStore(file)
        val expected = DesktopUserPreferences(
            languageTag = "de",
            fptnMaxReconnectAttempts = 7,
            fptnReconnectPauseSeconds = 8,
            singboxProbeTimeoutSeconds = 9,
        )
        val defaults = DesktopUserPreferences()
        val recovered = mapOf(
            "fptnMaxReconnectAttempts" to expected.copy(
                fptnMaxReconnectAttempts = defaults.fptnMaxReconnectAttempts,
            ),
            "fptnReconnectPauseSeconds" to expected.copy(
                fptnReconnectPauseSeconds = defaults.fptnReconnectPauseSeconds,
            ),
            "singboxProbeTimeoutSeconds" to expected.copy(
                singboxProbeTimeoutSeconds = defaults.singboxProbeTimeoutSeconds,
            ),
        )
        val canonical = mapOf(
            "fptnMaxReconnectAttempts" to "5",
            "fptnReconnectPauseSeconds" to "2",
            "singboxProbeTimeoutSeconds" to "3",
        )
        for ((key, restored) in recovered) {
            for (invalid in listOf("none", "0", "11")) {
                store.save(expected)
                val settings = readProperties(file)
                settings.setProperty(key, invalid)
                Files.newOutputStream(file).use { settings.store(it, null) }

                val loaded = DesktopPreferencesStore(file).load()
                assertEquals(restored, loaded, "$key=$invalid")
                store.save(loaded)
                assertEquals(canonical.getValue(key), readProperties(file).getProperty(key))
                assertEquals(restored, DesktopPreferencesStore(file).load(), "$key after save")
            }
        }
    }

    @Test
    fun `minimum and maximum reconnect and probe settings survive restart`() {
        val file = root.resolve("preferences.properties")
        for (limit in listOf(1, 10)) {
            val selected = DesktopUserPreferences(
                fptnMaxReconnectAttempts = limit,
                fptnReconnectPauseSeconds = limit,
                singboxProbeTimeoutSeconds = limit,
            )
            DesktopPreferencesStore(file).save(selected)
            assertEquals(selected, DesktopPreferencesStore(file).load())
        }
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

    private fun readProperties(file: Path): Properties = Properties().also { properties ->
        Files.newInputStream(file).use(properties::load)
    }
}
