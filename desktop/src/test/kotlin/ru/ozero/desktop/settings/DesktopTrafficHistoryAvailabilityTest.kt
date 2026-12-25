package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class DesktopTrafficHistoryAvailabilityTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `unknown existing history presence never caches empty data or loses completed sessions`() {
        val parent = Files.createDirectory(directory.resolve("history"))
        val file = parent.resolve("sessions.json")
        val writer = DesktopTrafficStatsStore(file)
        val originalId = writer.startSession("WARP", startedAt = 1_000L)
        writer.updateTraffic(originalId, rxBytes = 500L, txBytes = 200L)
        writer.finishSession(originalId, endedAt = 2_000L)
        val original = writer.load().single()
        val originalBytes = Files.readAllBytes(file)

        val reader = DesktopTrafficStatsStore(file)
        assumeTrue(Files.getFileStore(parent).supportsFileAttributeView("posix"))
        val originalMode = Files.getPosixFilePermissions(parent)
        val unavailableRead = try {
            Files.setPosixFilePermissions(parent, emptySet<PosixFilePermission>())
            assumeTrue(!Files.exists(file, NOFOLLOW_LINKS) && !Files.notExists(file, NOFOLLOW_LINKS))
            runCatching { reader.loadForPublication() }
        } finally {
            Files.setPosixFilePermissions(parent, originalMode)
        }
        assertArrayEquals(originalBytes, Files.readAllBytes(file))

        val newId = reader.startSession("BYEDPI", startedAt = 3_000L)
        reader.finishSession(newId, endedAt = 4_000L)
        val reopened = DesktopTrafficStatsStore(file).load()
        assertAll(
            { assertTrue(unavailableRead.exceptionOrNull() is IOException) },
            { assertEquals(setOf(originalId, newId), reopened.map { it.id }.toSet()) },
            { assertEquals(original, reopened.firstOrNull { it.id == originalId }) },
        )
    }
}
