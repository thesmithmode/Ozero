package ru.ozero.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingleInstanceLockTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `only one process can hold the application lock`() {
        val path = directory.resolve("ozero.lock")
        val first = DesktopSingleInstanceLock.acquire(path)

        assertNotNull(first)
        assertNull(DesktopSingleInstanceLock.acquire(path))

        first?.close()

        assertNotNull(DesktopSingleInstanceLock.acquire(path)?.also(AutoCloseable::close))
        assertTrue(Files.isRegularFile(path))
    }

    @Test
    fun `lock creates missing parent directories and restricts POSIX permissions`() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val path = directory.resolve("private/nested/ozero.lock")

        val lock = DesktopSingleInstanceLock.acquire(path) ?: error("The instance lock was not acquired")
        lock.use {
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(path),
            )
        }
    }

    @Test
    fun `symbolic link lock paths are refused without modifying the target`() {
        val target = directory.resolve("target")
        val link = directory.resolve("ozero.lock")
        Files.writeString(target, "target contents")
        Files.createSymbolicLink(link, target.fileName)

        assertThrows(IllegalArgumentException::class.java) { DesktopSingleInstanceLock.acquire(link) }
        assertEquals("target contents", Files.readString(target))
    }

    @Test
    fun `IO failures are wrapped with fixed lock acquisition context`() {
        val path = directory.resolve("directory-lock")
        Files.createDirectory(path)

        val failure = assertThrows(IOException::class.java) { DesktopSingleInstanceLock.acquire(path) }

        assertEquals("Could not acquire the desktop instance lock", failure.message)
        assertTrue(failure.cause is IOException)
    }
}
