package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.FileSystems
import java.nio.file.attribute.PosixFilePermission
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopTrafficStatsStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `persists measured session and reloads it as completed`() {
        val store = DesktopTrafficStatsStore(directory.resolve("history.json")) { 2_000L }
        val id = store.startSession("WARP", startedAt = 1_000L)
        store.updateTraffic(id, rxBytes = 500L, txBytes = 200L)
        store.finishSession(id, endedAt = 2_000L)

        val loaded = DesktopTrafficStatsStore(directory.resolve("history.json")) { 3_000L }.load()

        assertEquals(1, loaded.size)
        assertEquals(id, loaded.single().id)
        assertEquals(500L, loaded.single().rxBytes)
        assertEquals(200L, loaded.single().txBytes)
        assertEquals(1_000L, loaded.single().durationMs)
        assertEquals(DesktopSessionStatus.DISCONNECTED, loaded.single().status)
    }

    @Test
    fun `history file and directory use owner-only permissions where supported`() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        val file = directory.resolve("history.json")
        val store = DesktopTrafficStatsStore(file)
        val id = store.startSession("WARP", startedAt = 1_000L)
        store.finishSession(id, endedAt = 2_000L)

        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
            Files.getPosixFilePermissions(file),
        )
        assertEquals(
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
            Files.getPosixFilePermissions(directory),
        )
    }

    @Test
    fun `recovers interrupted sessions as failed without claiming unknown counters`() {
        val file = directory.resolve("history.json")
        val first = DesktopTrafficStatsStore(file) { 2_000L }
        first.startSession("WARP", startedAt = 1_000L)

        val recovered = DesktopTrafficStatsStore(file) { 4_000L }.load().single()

        assertEquals(DesktopSessionStatus.FAILED, recovered.status)
        assertEquals(4_000L, recovered.endedAt)
        assertEquals(3_000L, recovered.durationMs)
        assertEquals(null, recovered.rxBytes)
        assertEquals(null, recovered.txBytes)
    }

    @Test
    fun `rejects symbolic link history without overwriting its target`() {
        val target = directory.resolve("other.json")
        val file = directory.resolve("history.json")
        Files.writeString(target, "preserve")
        try {
            Files.createSymbolicLink(file, target.fileName)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this runner")
        }
        val store = DesktopTrafficStatsStore(file)

        val failure = assertThrows(java.io.IOException::class.java) {
            store.startSession("WARP", startedAt = 1_000L)
        }

        assertEquals("Desktop traffic history file is invalid", failure.message)
        assertEquals("preserve", Files.readString(target))
        assertTrue(Files.isSymbolicLink(file))
        assertFalse(Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }
}
