package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogExportTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `writes utf8 export through an atomic sibling file`() {
        val target = directory.resolve("ozero.log")

        DesktopLogExport.write(target, "строка журнала\n")

        assertEquals("строка журнала\n", Files.readString(target))
        assertEquals(
            listOf("ozero.log"),
            Files.list(directory).use { paths ->
                paths.map { it.fileName.toString() }.toList()
            }
        )
    }

    @Test
    fun `re-sanitizes legacy log contents before export`() {
        val target = directory.resolve("legacy.log")
        val legacyLine = "2026-11-30T07:00:00Z ERROR [desktop] token=old-secret"

        DesktopLogExport.write(target, "$legacyLine\n")

        val exported = Files.readString(target)
        assertTrue(exported.endsWith("token=<redacted>\n"))
        assertFalse(exported.contains("old-secret"))
        assertEquals(
            "2026-11-30T07:00:00Z ERROR [desktop] token=<redacted>\n",
            DesktopLogExport.sanitize("$legacyLine\n"),
        )
    }

    @Test
    fun `refuses to replace symbolic link target`() {
        val protected = directory.resolve("protected.txt")
        val target = directory.resolve("ozero.log")
        Files.writeString(protected, "keep")
        try {
            Files.createSymbolicLink(target, protected.fileName)
        } catch (_: Exception) {
            assumeTrue(false, "Symbolic links are unavailable on this runner")
        }

        val failure = assertThrows(java.io.IOException::class.java) {
            DesktopLogExport.write(target, "replace")
        }

        assertEquals("Log export path is not a regular file", failure.message)
        assertEquals("keep", Files.readString(protected))
        assertTrue(Files.isSymbolicLink(target))
        assertFalse(Files.isRegularFile(target, java.nio.file.LinkOption.NOFOLLOW_LINKS))
    }
}
