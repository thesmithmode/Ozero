package ru.ozero.desktop.settings

import java.nio.charset.MalformedInputException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopLogRotationContextTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `a complete current tail need not decode a damaged older rotation`() {
        val log = directory.resolve("desktop.log")
        Files.writeString(log, "earlier\nlast\n")
        Files.write(directory.resolve("desktop.log.1"), byteArrayOf(0xff.toByte()))
        assertEquals(listOf("last"), DesktopLogStore(log).readRecent(1))
    }

    @Test
    fun `an ambiguous current tail uses the older continuation state`() {
        val log = directory.resolve("desktop.log")
        val previous = directory.resolve("desktop.log.1")
        Files.writeString(log, "  continuation\n")
        val store = DesktopLogStore(log)
        Files.writeString(previous, "ordinary entry\n")
        assertEquals(listOf("  continuation"), store.readRecent(1))
        Files.writeString(previous, "Authorization:\n")
        assertEquals(listOf("<redacted>"), store.readRecent(1))
        Files.write(previous, byteArrayOf(0xff.toByte()))
        assertThrows(MalformedInputException::class.java) { store.readRecent(1) }
    }

    @Test
    fun `a request spanning both files preserves chronology`() {
        val log = directory.resolve("desktop.log")
        Files.writeString(log, "current\n")
        Files.writeString(directory.resolve("desktop.log.1"), "first\nsecond\n")
        assertEquals(listOf("second", "current"), DesktopLogStore(log).readRecent(2))
    }
}
