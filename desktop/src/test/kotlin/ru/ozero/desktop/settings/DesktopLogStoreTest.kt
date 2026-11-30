package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogStoreTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `append stores bounded sanitized events and clear removes log files`() {
        val logFile = directory.resolve("desktop.log")
        val store = DesktopLogStore(logFile, fixedClock())

        store.append(
            DesktopLogStore.Level.ERROR,
            "sing-box\nworker",
            "failed vless://alice:private-pass@proxy.invalid token=private-token " + "A".repeat(48),
        )

        val entry = store.readRecent().single()
        assertTrue(entry.startsWith("2026-11-30T07:00:00Z ERROR [sing-box worker]"))
        assertTrue(entry.contains("<redacted-uri>"))
        assertTrue(entry.contains("token=<redacted>"))
        assertFalse(entry.contains("private-pass"))
        assertFalse(entry.contains("private-token"))
        assertFalse(entry.contains("A".repeat(48)))

        store.clear()

        assertTrue(store.readRecent().isEmpty())
        assertFalse(Files.exists(logFile))
        assertFalse(Files.exists(directory.resolve("desktop.log.1")))
    }

    @Test
    fun `append rotates files at the size limit and keeps recent entries bounded`() {
        val logFile = directory.resolve("desktop.log")
        val store = DesktopLogStore(logFile, fixedClock())
        val rotationPayload = ("x".repeat(31) + " ").repeat(64)
        repeat(520) { index ->
            store.append(DesktopLogStore.Level.INFO, "desktop", "event-$index $rotationPayload")
        }

        val recent = store.readRecent()

        assertTrue(Files.exists(directory.resolve("desktop.log.1")))
        assertTrue(Files.size(logFile) <= DesktopLogStore.MAX_FILE_SIZE_BYTES)
        assertTrue(Files.size(directory.resolve("desktop.log.1")) <= DesktopLogStore.MAX_FILE_SIZE_BYTES)
        assertEquals(DesktopLogStore.MAX_RECENT_LINES, recent.size)
        assertTrue(recent.last().contains("event-519"))
    }

    @Test
    fun `clear rejects symbolic link paths`() {
        val target = directory.resolve("outside.log")
        Files.writeString(target, "keep")
        val linkedLog = directory.resolve("desktop.log")
        try {
            Files.createSymbolicLink(linkedLog, target.fileName)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this runner")
        }
        val store = DesktopLogStore(linkedLog, fixedClock())

        val failure = org.junit.jupiter.api.Assertions.assertThrows(java.io.IOException::class.java) {
            store.clear()
        }

        assertEquals("Desktop log path is not a regular file", failure.message)
        assertEquals("keep", Files.readString(target))
    }

    private fun fixedClock(): Clock = Clock.fixed(Instant.parse("2026-11-30T07:00:00Z"), ZoneOffset.UTC)
}
