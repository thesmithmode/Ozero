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
        assertEquals(listOf("ozero.log"), Files.list(directory).use { paths -> paths.map { it.fileName.toString() }.toList() })
    }

    @Test
    fun `sanitizes existing log content again at export and copy boundaries`() {
        val target = directory.resolve("ozero.log")
        val source = "INFO [Proxy] password=secret-value\nERROR [FPTN] https://user:pass@example.invalid/path\n"

        DesktopLogExport.write(target, source)

        val sanitized = "INFO [Proxy] password=<redacted>\nERROR [FPTN] https://<redacted>@example.invalid/path\n"
        assertEquals(sanitized, Files.readString(target))
        assertEquals(sanitized, DesktopLogExport.sanitize(source))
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
