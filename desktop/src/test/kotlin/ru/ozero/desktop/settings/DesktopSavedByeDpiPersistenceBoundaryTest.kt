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

class DesktopSavedByeDpiPersistenceBoundaryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `failure to secure replacement leaves the previous settings intact`() {
        val path = directory.resolve("byedpi.json")
        val initial = DesktopByeDpiSettings(args = "-s1", useUiMode = false)
        DesktopByeDpiSettingsStore(path).save(initial)
        val failing = DesktopByeDpiSettingsStore(path, secureReplacement = { throw IOException("denied") })

        assertThrows(IOException::class.java) { failing.save(initial.copy(args = "-s2")) }
        assertEquals(initial, DesktopByeDpiSettingsStore(path).load())
    }

    @Test
    fun `malformed saved strategy metadata never replaces a valid user library with defaults`() {
        val entries = DesktopSavedByeDpiStrategies.edit(
            DesktopSavedByeDpiStrategies.edit(emptyList(), null, "One", "-s2", 100),
            null,
            "Two",
            "-s3",
            200,
        )
        val settings = DesktopByeDpiSettings(savedStrategies = entries)
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        store.save(settings)
        val original = Files.readString(path)
        val mutations: List<(JSONArray) -> Unit> = listOf(
            { it.getJSONObject(0).put("addedAt", "100") },
            { it.getJSONObject(0).put("addedAt", 1.5) },
            { it.getJSONObject(0).put("addedAt", 0) },
            { it.getJSONObject(0).put("name", " trailing ") },
            { it.getJSONObject(0).put("name", "bad\u0000name") },
            { it.getJSONObject(0).put("id", "not-a-uuid") },
            { it.getJSONObject(0).put("id", it.getJSONObject(1).getString("id")) },
            { it.getJSONObject(0).put("pinned", "true") },
            { it.getJSONObject(0).put("unexpected", true) },
            { it.getJSONObject(0).remove("name") },
        )
        for (mutate in mutations) {
            val corrupted = JSONObject(original)
            mutate(corrupted.getJSONArray("savedStrategies"))
            val bytes = corrupted.toString()
            Files.writeString(path, bytes)
            assertThrows(IOException::class.java) { store.load() }
            assertEquals(bytes, Files.readString(path), "Refuse corrupt data without overwriting it")
        }
        Files.writeString(path, original)
        assertEquals(settings, store.load())
        assertEquals(100L, store.load().savedStrategies.first().addedAtMillis)
        assertEquals(200L, store.load().savedStrategies.last().addedAtMillis)
    }
}
