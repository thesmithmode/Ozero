package ru.ozero.desktop.settings

import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopByeDpiSettingsTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun persistsUiArgumentsAndHostsAndBuildsValidatedRuntimeConfig() {
        val settings = DesktopByeDpiSettings(
            args = "-Kt,h -s2+h -An",
            hostsMode = DesktopByeDpiHostsMode.WHITELIST,
            hosts = listOf("example.com", "cdn.example.com"),
        )
        val store = DesktopByeDpiSettingsStore(directory.resolve("byedpi.json"))

        store.save(settings)

        assertEquals(settings, store.load())
        val config = JSONObject(settings.runtimeConfig())
        assertEquals(settings.args, config.getString("args"))
        assertEquals(0, config.getInt("socksPort"))
        assertEquals("WHITELIST", config.getString("hostsMode"))
        assertEquals(2, config.getJSONArray("hosts").length())
    }

    @Test
    fun rejectsUnsupportedArgumentsAndInvalidHostsBeforeRuntime() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings(args = "--daemon").runtimeConfig()
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings(hosts = listOf("bad host.example")).runtimeConfig()
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.WHITELIST).runtimeConfig()
        }
    }
}
