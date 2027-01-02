package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopPreferencesTruncationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a complete leading property does not make an interrupted save safe to overwrite`() {
        val path = directory.resolve("preferences.properties")
        val original = DesktopUserPreferences(languageTag = "fr", autoConnect = true, ipv6Enabled = true)
        DesktopPreferencesStore(path).save(original)
        val complete = Files.readAllBytes(path)
        val lines = complete.toString(Charsets.ISO_8859_1).lines()
        val first = lines.indexOfFirst { it.contains('=') && it.substringAfter('=').isNotBlank() }
        check(first >= 0)
        val prefix = lines.take(first + 1).joinToString("\n", postfix = "\n")
        for (tail in listOf("", "languageT", "languageTag=f")) {
            val damaged = (prefix + tail).toByteArray(Charsets.ISO_8859_1)
            for (migrate in listOf(false, true)) {
                Files.write(path, damaged)
                val store = DesktopPreferencesStore(path)
                val fallback = if (migrate) store.loadMigratingLegacySetup { false } else store.loadForStartup()
                assertThrows(IOException::class.java) { store.save(fallback.copy(languageTag = "en")) }
                assertThrows(IOException::class.java) { store.loadForBackup() }
                assertArrayEquals(damaged, Files.readAllBytes(path))
                Files.write(path, complete)
                assertEquals(original, store.loadForStartup())
            }
        }
    }

    @Test
    fun `truncation before the first value preserves the existing backup`() {
        val source = directory.resolve("preferences.properties")
        val backup = directory.resolve("backup.properties")
        val store = DesktopPreferencesStore(source)
        store.save(DesktopUserPreferences(languageTag = "fr"))
        store.exportBackup(backup)
        val saved = Files.readAllBytes(backup)
        val header = Files.readAllLines(source, Charsets.ISO_8859_1).first()
        for (prefix in listOf("", header.take(3), header, "languageTag=")) {
            Files.writeString(source, prefix)
            assertThrows(IOException::class.java) { store.exportBackup(backup) }
            assertArrayEquals(saved, Files.readAllBytes(backup))
            assertEquals(prefix, Files.readString(source))
        }
    }

    @Test
    fun `legacy last line without a newline remains editable across restart`() {
        val path = directory.resolve("legacy.properties")
        Files.writeString(path, "languageTag=fr\nautoConnect=true")
        val store = DesktopPreferencesStore(path)
        val loaded = store.loadForStartup()
        assertEquals(DesktopUserPreferences(languageTag = "fr", autoConnect = true), loaded)
        val updated = loaded.copy(ipv6Enabled = true)
        store.save(updated)
        assertEquals(updated, DesktopPreferencesStore(path).loadForStartup())
    }
}
