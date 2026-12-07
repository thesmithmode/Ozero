package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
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
}
