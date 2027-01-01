package ru.ozero.desktop.settings

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogExportBoundaryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `sanitize preserves line endings and does not invent a final newline`() {
        val source = "INFO [one] token=first-secret\nWARN [two] password=second-secret"

        val sanitized = DesktopLogExport.sanitize(source)

        assertEquals("INFO [one] token=<redacted>\nWARN [two] password=<redacted>", sanitized)
        assertEquals("", DesktopLogExport.sanitize(""))
        assertEquals("\n", DesktopLogExport.sanitize("\n"))
    }

    @Test
    fun `mixed export separators preserve masking across folded headers`() {
        val source = "Authorization:\r\nBearer\r\nprivate-value\n\r\nINFO [app] ready"
        val expected = "Authorization=<redacted> \n<redacted> \n<redacted>\n \nINFO [app] ready"
        assertEquals(expected, DesktopLogExport.sanitize(source))
    }

    @Test
    fun `write rejects a missing or non-directory parent without creating output`() {
        val missingParentTarget = directory.resolve("missing").resolve("export.log")
        val missingParentFailure = assertThrows(IOException::class.java) {
            DesktopLogExport.write(missingParentTarget, "entry")
        }
        assertEquals("Log export directory is not a regular directory", missingParentFailure.message)
        assertFalse(Files.exists(missingParentTarget.parent))

        val parentFile = directory.resolve("parent-file")
        Files.writeString(parentFile, "preserve")
        val nonDirectoryFailure = assertThrows(IOException::class.java) {
            DesktopLogExport.write(parentFile.resolve("export.log"), "entry")
        }
        assertEquals("Log export directory is not a regular directory", nonDirectoryFailure.message)
        assertEquals("preserve", Files.readString(parentFile))
    }

    @Test
    fun `write refuses to replace a directory and preserves it`() {
        val target = Files.createDirectory(directory.resolve("export.log"))

        val failure = assertThrows(IOException::class.java) {
            DesktopLogExport.write(target, "entry")
        }

        assertEquals("Log export path is not a regular file", failure.message)
        assertTrue(Files.isDirectory(target))
        val entries = Files.list(directory).use { paths -> paths.map { it.fileName.toString() }.toList() }
        assertEquals(listOf("export.log"), entries)
    }
}
