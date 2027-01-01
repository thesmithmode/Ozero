package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogRetentionPrivacyMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `append bounds component and message after sanitizing`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"), fixedClock())
        val component = ("component\n" + "界".repeat(60))
        val message = "界".repeat(3_000)

        store.append(DesktopLogStore.Level.ERROR, component, message)

        val entry = store.readRecent().single()
        assertTrue(entry.contains("ERROR [component " + "界".repeat(38) + "]"))
        assertEquals(2_048, entry.substringAfter("] ").length)
        assertEquals("界".repeat(2_048), entry.substringAfter("] "))
        assertTrue(Files.size(store.location()) < DesktopLogStore.MAX_FILE_SIZE_BYTES)
    }

    @Test
    fun `readRecent keeps newest tail and rejects limits outside supported range`() {
        val store = DesktopLogStore(directory.resolve("desktop.log"), fixedClock())
        repeat(3) { index -> store.append(DesktopLogStore.Level.INFO, "test", "event-$index") }

        assertEquals(listOf("event-2"), store.readRecent(limit = 1).map { it.substringAfter("] ") })
        assertEquals(3, store.readRecent(limit = 3).size)
        listOf(0, DesktopLogStore.MAX_RECENT_LINES + 1).forEach { invalidLimit ->
            assertThrows(IllegalArgumentException::class.java) { store.readRecent(invalidLimit) }
        }
    }

    @Test
    fun `rotation occurs only when the next complete entry would exceed the file limit`() {
        val log = directory.resolve("desktop.log")
        val store = DesktopLogStore(log, fixedClock())
        val firstLine = "2026-12-10T00:00:00Z INFO [test] edge\n"
        val firstBytes = firstLine.toByteArray(Charsets.UTF_8).size
        Files.writeString(log, "x".repeat((DesktopLogStore.MAX_FILE_SIZE_BYTES - firstBytes).toInt()))

        store.append(DesktopLogStore.Level.INFO, "test", "edge")

        assertEquals(DesktopLogStore.MAX_FILE_SIZE_BYTES, Files.size(log))
        assertFalse(Files.exists(directory.resolve("desktop.log.1")))

        store.append(DesktopLogStore.Level.INFO, "test", "next")

        assertEquals(DesktopLogStore.MAX_FILE_SIZE_BYTES, Files.size(directory.resolve("desktop.log.1")))
        assertTrue(Files.readString(log).endsWith(" INFO [test] next\n"))
    }

    @Test
    fun `log and export files use private POSIX permissions when supported`() {
        assumeTrue(FileSystemsPosix.available(directory), "POSIX permissions are unavailable")
        val log = directory.resolve("desktop.log")
        DesktopLogStore(log, fixedClock()).append(DesktopLogStore.Level.INFO, "private", "entry")
        val export = directory.resolve("export.log")
        DesktopLogExport.write(export, "entry\n")

        val privateFile = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
        val privateDirectory = privateFile + PosixFilePermission.OWNER_EXECUTE
        assertEquals(privateFile, Files.getPosixFilePermissions(log))
        assertEquals(privateFile, Files.getPosixFilePermissions(export))
        assertEquals(
            privateDirectory,
            Files.getPosixFilePermissions(directory),
        )
    }

    @Test
    fun `export re-sanitizes every legacy line and atomically replaces previous contents`() {
        val target = directory.resolve("export.log")
        Files.writeString(target, "previous contents")
        val contents = "token=legacy-secret vless://user:pass@private.example:443\r\n\npassword=second-secret\n"

        DesktopLogExport.write(target, contents)

        val exported = Files.readString(target)
        assertFalse(exported.contains("legacy-secret"))
        assertFalse(exported.contains("user:pass"))
        assertFalse(exported.contains("private.example"))
        assertFalse(exported.contains("second-secret"))
        assertEquals("token=<redacted> <redacted-uri>\n\npassword=<redacted>\n", exported)
        val remainingFiles = Files.list(directory).use { paths -> paths.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("export.log"), remainingFiles)
    }

    @Test
    fun `export normalizes line separators without adding spaces or dropping blank lines`() {
        val cases = listOf(
            "" to "",
            "\n" to "\n",
            "one\n\n" to "one\n\n",
            "one\r\ntwo" to "one\ntwo",
            "one\r\n" to "one\n",
            "one\r\rthree" to "one\n\nthree",
            "one \r\n\r\n" to "one \n\n",
        )
        cases.forEach { (source, expected) ->
            val label = "source=${source.toByteArray().contentToString()}"
            assertEquals(expected, DesktopLogExport.sanitize(source), label)
        }
    }

    @Test
    fun `clear removes active and rotated logs while preserving unrelated files`() {
        val log = directory.resolve("desktop.log")
        val backup = directory.resolve("desktop.log.1")
        val unrelated = directory.resolve("keep.txt")
        Files.writeString(log, "active")
        Files.writeString(backup, "backup")
        Files.writeString(unrelated, "keep")

        DesktopLogStore(log, fixedClock()).clear()

        assertFalse(Files.exists(log))
        assertFalse(Files.exists(backup))
        assertEquals("keep", Files.readString(unrelated))
    }

    @Test
    fun `append refuses a directory at the log path without changing its contents`() {
        val log = Files.createDirectory(directory.resolve("desktop.log"))
        val marker = Files.writeString(log.resolve("marker"), "preserve")

        val failure = assertThrows(java.io.IOException::class.java) {
            DesktopLogStore(log, fixedClock()).append(DesktopLogStore.Level.INFO, "test", "entry")
        }

        assertEquals("Desktop log path is not a regular file", failure.message)
        assertEquals("preserve", Files.readString(marker))
    }

    private fun fixedClock(): Clock = Clock.fixed(Instant.parse("2026-12-10T00:00:00Z"), ZoneOffset.UTC)

    private object FileSystemsPosix {
        fun available(path: Path): Boolean =
            Files.getFileStore(path).supportsFileAttributeView("posix")
    }
}
