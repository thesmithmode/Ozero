package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Properties

internal class DesktopPreferencesBackupSourceTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `strict backup read refuses unknown source presence and preserves the existing file`() {
        val (source, store) = savedSource()
        val original = Files.readAllBytes(source)
        withUnsearchableParent(source) {
            assertThrows(IOException::class.java) { store.loadForBackup() }
        }
        assertArrayEquals(original, Files.readAllBytes(source))
        assertEquals("fr-FR", store.loadForBackup().languageTag)
    }

    @Test
    fun `default preference export refuses inaccessible source without replacing previous backup`() {
        val (source, store) = savedSource()
        val original = Files.readAllBytes(source)
        val archive = temporaryDirectory.resolve("existing-backup.properties")
        val previous = byteArrayOf(1, 2, 3)
        Files.write(archive, previous)
        withUnsearchableParent(source) {
            assertThrows(IOException::class.java) { store.exportBackup(archive) }
            assertArrayEquals(previous, Files.readAllBytes(archive))
        }
        assertArrayEquals(original, Files.readAllBytes(source))
        store.exportBackup(archive)
        assertEquals("fr-FR", properties(archive).getProperty("languageTag"))
        assertArrayEquals(original, Files.readAllBytes(source))
    }

    @Test
    fun `default preference export refuses malformed saved source but permits normal startup fallback`() {
        val (source, store) = savedSource()
        Files.writeString(source, "languageTag=\\uZZZZ\n")
        val original = Files.readAllBytes(source)
        val archive = temporaryDirectory.resolve("existing-backup.properties")
        Files.writeString(archive, "previous")
        assertEquals(DesktopUserPreferences(), store.load())
        assertThrows(IOException::class.java) { store.exportBackup(archive) }
        assertEquals("previous", Files.readString(archive))
        assertArrayEquals(original, Files.readAllBytes(source))
    }

    @Test
    fun `confirmed absence is a legitimate default backup and does not create source settings`() {
        val source = temporaryDirectory.resolve("missing.properties")
        val archive = temporaryDirectory.resolve("new-backup.properties")
        val store = DesktopPreferencesStore(source)
        assertEquals(DesktopUserPreferences(), store.loadForBackup())
        store.exportBackup(archive)
        assertEquals("false", properties(archive).getProperty("autoConnect"))
        assertFalse(Files.exists(source, NOFOLLOW_LINKS))
    }

    private fun savedSource(): Pair<Path, DesktopPreferencesStore> {
        val parent = Files.createDirectory(temporaryDirectory.resolve("settings"))
        val source = parent.resolve("preferences.properties")
        val store = DesktopPreferencesStore(source)
        store.save(DesktopUserPreferences(languageTag = "fr-FR"))
        return source to store
    }

    private fun withUnsearchableParent(source: Path, block: () -> Unit) {
        val parent = source.parent
        assumeTrue(Files.getFileStore(parent).supportsFileAttributeView("posix"))
        val originalMode = Files.getPosixFilePermissions(parent)
        try {
            Files.setPosixFilePermissions(parent, emptySet<PosixFilePermission>())
            assumeTrue(!Files.exists(source, NOFOLLOW_LINKS) && !Files.notExists(source, NOFOLLOW_LINKS))
            block()
        } finally {
            Files.setPosixFilePermissions(parent, originalMode)
        }
    }

    private fun properties(path: Path) = Properties().also { result ->
        Files.newInputStream(path).use(result::load)
    }
}
