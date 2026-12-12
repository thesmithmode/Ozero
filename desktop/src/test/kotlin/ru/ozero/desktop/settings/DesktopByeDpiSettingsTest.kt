package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONArray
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

    @Test
    fun `missing settings use defaults while malformed documents remain available for recovery`() {
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        assertEquals(DesktopByeDpiSettings(), store.load())
        store.save(DesktopByeDpiSettings())
        val valid = Files.readString(path)
        val corrupt = listOf(
            "{",
            JSONObject(valid).put("version", 2),
            JSONObject(valid).put("extra", false),
            JSONObject(valid).put("args", 7),
            JSONObject(valid).put("args", "--daemon"),
            JSONObject(valid).put("hostsMode", "UNKNOWN"),
            JSONObject(valid).put("hostsMode", "WHITELIST"),
            JSONObject(valid).put("hosts", true),
            JSONObject(valid).put("hosts", JSONArray().put(7)),
            JSONObject(valid).put("hosts", JSONArray().put("bad host")),
        )
        corrupt.forEachIndexed { index, document ->
            Files.writeString(path, document.toString())
            val failure = assertThrows(IOException::class.java) { store.load() }
            assertEquals("ByeDPI settings file is invalid", failure.message, "case $index")
            assertEquals(document.toString(), Files.readString(path))
        }
        store.save(DesktopByeDpiSettings(hosts = listOf(" example.org ", "example.org")))
        assertEquals(listOf("example.org"), store.load().hosts)
    }

    @Test
    fun `serialized size includes JSON overhead and failed replacement keeps the last valid settings`() {
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        val initial = DesktopByeDpiSettings()
        store.save(initial)
        val original = Files.readString(path)
        val hosts = List(DesktopByeDpiSettings.MAX_HOSTS) { index ->
            listOf(index.toString().padStart(63, 'a'), "b".repeat(63), "c".repeat(63), "d".repeat(61))
                .joinToString(".")
        }
        val failure = assertThrows(IOException::class.java) { store.save(initial.copy(hosts = hosts)) }
        assertEquals("ByeDPI settings exceed size limit", failure.message)
        assertEquals(original, Files.readString(path))
        Files.writeString(path, original.padEnd(DesktopByeDpiSettings.MAX_FILE_BYTES.toInt()))
        assertEquals(initial, store.load())
        Files.writeString(path, Files.readString(path) + " ")
        val readFailure = assertThrows(IOException::class.java) { store.load() }
        assertEquals(failure.message, readFailure.message)
    }

    @Test
    fun `store refuses directory targets for both read and replacement`() {
        val path = Files.createDirectory(directory.resolve("byedpi.json"))
        val marker = Files.writeString(path.resolve("marker"), "unchanged")
        val store = DesktopByeDpiSettingsStore(path)
        val read = assertThrows(IOException::class.java) { store.load() }
        val write = assertThrows(IOException::class.java) { store.save(DesktopByeDpiSettings()) }
        assertEquals("ByeDPI settings path is not a regular file", read.message)
        assertEquals(read.message, write.message)
        assertEquals("unchanged", Files.readString(marker))
    }
}
