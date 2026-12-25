package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogAvailabilityTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `unknown log presence does not look like an empty journal`() {
        val directory = Files.createDirectory(temporary.resolve("logs"))
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val current = directory.resolve("desktop.log")
        val previous = directory.resolve("desktop.log.1")
        val currentText = "ordinary current entry\n"
        val previousText = "ordinary previous entry\n"
        Files.write(current, currentText.toByteArray(Charsets.UTF_8))
        Files.write(previous, previousText.toByteArray(Charsets.UTF_8))
        val store = DesktopLogStore(current)
        val expected = listOf("ordinary previous entry", "ordinary current entry")
        assertEquals(expected, store.readRecent())
        val permissions = Files.getPosixFilePermissions(directory)
        try {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("---------"))
            assumeTrue(!Files.exists(current, LinkOption.NOFOLLOW_LINKS))
            assumeTrue(!Files.notExists(current, LinkOption.NOFOLLOW_LINKS))
            assertThrows(IOException::class.java) { store.readRecent() }
        } finally {
            Files.setPosixFilePermissions(directory, permissions)
        }
        assertEquals(currentText, String(Files.readAllBytes(current), Charsets.UTF_8))
        assertEquals(previousText, String(Files.readAllBytes(previous), Charsets.UTF_8))
        assertEquals(expected, store.readRecent())
    }

    @Test
    fun `known missing journal is empty and interrupted rotation remains readable`() {
        val current = temporary.resolve("desktop.log")
        val previous = temporary.resolve("desktop.log.1")
        val store = DesktopLogStore(current)
        assertTrue(store.readRecent().isEmpty())
        assertFalse(Files.exists(current))
        assertFalse(Files.exists(previous))
        Files.write(previous, "ordinary rotated entry\n".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("ordinary rotated entry"), store.readRecent())
        assertFalse(Files.exists(current))
    }
}
