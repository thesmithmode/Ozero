package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSavedByeDpiStrategyTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `library persists and stays dormant until the active arguments are explicitly changed`() {
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        val initial = DesktopByeDpiSettings(hostsMode = DesktopByeDpiHostsMode.BLACKLIST, hosts = listOf("example.com"))
        store.save(initial)
        assertEquals(1, JSONObject(Files.readString(path)).getInt("version"))
        val library = DesktopSavedByeDpiStrategies.edit(emptyList(), null, " Primary ", "-s2 -An", 100)
        val entry = library.single()
        val edited = DesktopSavedByeDpiStrategies.edit(
            listOf(entry.copy(pinned = true)), entry.id, "Updated", "-s3", 200,
        )
        val settings = initial.copy(savedStrategies = edited)
        store.save(settings)
        assertEquals(2, JSONObject(Files.readString(path)).getInt("version"))
        assertEquals(settings, store.load())
        assertEquals(initial.runtimeConfig(), store.load().runtimeConfig())
        val saved = edited.single()
        assertEquals(entry.id, saved.id)
        assertEquals(100L, saved.addedAtMillis)
        assertTrue(saved.pinned)
        assertEquals("Updated", saved.name)
        val applied = store.load().copy(args = saved.args)
        store.save(applied)
        assertEquals(saved.args, JSONObject(store.load().runtimeConfig()).getString("args"))
        assertEquals(initial.hosts, applied.hosts)
        assertEquals(edited, applied.savedStrategies)
        store.save(applied.copy(savedStrategies = emptyList()))
        assertEquals(1, JSONObject(Files.readString(path)).getInt("version"))
    }

    @Test
    fun `invalid or duplicate edits preserve the last persisted valid document`() {
        val path = directory.resolve("byedpi.json")
        val store = DesktopByeDpiSettingsStore(path)
        val one = DesktopSavedByeDpiStrategies.edit(emptyList(), null, "one", "-s2")
        val two = DesktopSavedByeDpiStrategies.edit(one, null, "two", "-s3")
        store.save(DesktopByeDpiSettings(savedStrategies = two))
        val before = Files.readString(path)
        assertThrows(IllegalArgumentException::class.java) {
            DesktopSavedByeDpiStrategies.edit(two, two.last().id, "", "-s2")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopSavedByeDpiStrategies.edit(two, null, "", "--daemon")
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopSavedByeDpiStrategies.edit(two, null, "x".repeat(81), "-s4")
        }
        assertEquals(before, Files.readString(path))
        val malformed = JSONObject(before)
        malformed.getJSONArray("savedStrategies").getJSONObject(0).put("args", "--daemon")
        Files.writeString(path, malformed.toString())
        assertThrows(IOException::class.java) { store.load() }
        assertEquals(malformed.toString(), Files.readString(path))
    }

    @Test
    fun `saved Linux commands remain dormant data on Windows and cannot bypass runtime validation`() {
        val osName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Linux")
            val library = DesktopSavedByeDpiStrategies.edit(emptyList(), null, "Linux", "-F")
            val path = directory.resolve("byedpi.json")
            val store = DesktopByeDpiSettingsStore(path)
            store.save(DesktopByeDpiSettings(savedStrategies = library))
            System.setProperty("os.name", "Windows")
            assertEquals(library, store.load().savedStrategies)
            assertThrows(IllegalArgumentException::class.java) {
                store.load().copy(args = library.single().args).runtimeConfig()
            }
        } finally {
            if (osName == null) System.clearProperty("os.name") else System.setProperty("os.name", osName)
        }
    }

    @Test
    fun `encrypted backups include the library only when ByeDPI is selected`() {
        val library = DesktopSavedByeDpiStrategies.edit(emptyList(), null, "one", "-s2")
        val saved = DesktopByeDpiSettings(savedStrategies = library)
        val password = "correct horse battery staple".toCharArray()
        val backup = DesktopBackupData(
            preferences = DesktopUserPreferences(),
            warpProfiles = emptyList(),
            byeDpiSettings = saved,
            categories = setOf(BackupCategory.BYEDPI),
        )
        val archive = DesktopBackupArchive.encrypt(backup, password)
        assertEquals(15, archive[4].toInt())
        val restored = DesktopBackupArchive.decrypt(archive, password)
        assertEquals(saved, restored.byeDpiSettings)
        assertEquals(setOf(BackupCategory.BYEDPI), restored.categories)
        val coreOnly = DesktopBackupArchive.encrypt(backup.copy(categories = setOf(BackupCategory.CORE)), password)
        assertFalse(coreOnly[4].toInt() == 15)
        assertEquals(
            emptyList<DesktopSavedByeDpiStrategy>(),
            DesktopBackupArchive.decrypt(coreOnly, password).byeDpiSettings.savedStrategies
        )
    }

    @Test
    fun `full library cannot silently evict pinned or unpinned strategies`() {
        val entries = (1..DesktopSavedByeDpiStrategies.MAX_ENTRIES)
            .fold(emptyList<DesktopSavedByeDpiStrategy>()) { list, index ->
                DesktopSavedByeDpiStrategies.edit(list, null, "Strategy $index", "-s$index")
            }.mapIndexed { index, entry -> entry.copy(pinned = index == 0) }
        val store = DesktopByeDpiSettingsStore(directory.resolve("byedpi.json"))
        store.save(DesktopByeDpiSettings(savedStrategies = entries))
        assertThrows(IllegalArgumentException::class.java) {
            DesktopSavedByeDpiStrategies.edit(entries, null, "One more", "-s65")
        }
        assertEquals(entries, store.load().savedStrategies)
    }
}
