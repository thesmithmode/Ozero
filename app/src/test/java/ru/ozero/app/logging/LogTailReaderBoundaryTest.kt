package ru.ozero.app.logging

import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LogTailReaderBoundaryTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `an unavailable parent cannot prove that the journal prefix is absent`() {
        val active = Files.write(directory.resolve("active.log"), "ready".toByteArray(Charsets.UTF_8)).toFile()
        val parent = directory.resolve("not-a-directory")
        Files.write(parent, "unavailable".toByteArray(Charsets.UTF_8))

        val uncertain = LogTailReader.window(active, parent.resolve("previous.log").toFile(), 64, true)
        val absent = LogTailReader.window(active, directory.resolve("missing.log").toFile(), 64, true)

        assertEquals("ready", uncertain.text)
        assertTrue(uncertain.mayHaveOmittedPrefix)
        assertEquals("ready", absent.text)
        assertFalse(absent.mayHaveOmittedPrefix)
    }

    @Test
    fun `an unresolved legacy journal entry must keep its prefix uncertain`() {
        val active = Files.write(directory.resolve("active.log"), "ready".toByteArray(Charsets.UTF_8)).toFile()
        val unresolved = Files.createSymbolicLink(directory.resolve("previous.log"), directory.resolve("missing"))

        val window = LogTailReader.window(active, unresolved.toFile(), 64, true)

        assertEquals("ready", window.text)
        assertTrue(window.mayHaveOmittedPrefix)
    }

    @Test
    fun `sparse prefix proof refuses visible nonpadding and oversized omitted history`() {
        val visible = Files.write(directory.resolve("visible.log"), "oldready".toByteArray(Charsets.UTF_8)).toFile()
        val visibleTail = LogTailReader.window(visible, null, 5, true, proveSparsePrefix = true)
        assertEquals("ready", visibleTail.text)
        assertTrue(visibleTail.mayHaveOmittedPrefix)

        val large = directory.resolve("large.log").toFile()
        RandomAccessFile(large, "rw").use {
            it.seek(5_000_001L)
            it.write(byteArrayOf(0, 65))
        }
        val largeTail = LogTailReader.window(large, null, 2, true, proveSparsePrefix = true)
        assertEquals("\u0000A", largeTail.text)
        assertTrue(largeTail.mayHaveOmittedPrefix)
    }
}
