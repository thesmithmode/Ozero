package ru.ozero.app.logging

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class JournalTailContextTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun sparseLegacyLogFollowedByOrdinaryRecordsKeepsItsVisibleBytes() {
        val previous = root.resolve("previous.log").toFile()
        java.io.RandomAccessFile(previous, "rw").use {
            it.setLength(5_000_000L - 3)
            it.seek(it.length())
            it.write("ok\n!\n".toByteArray())
        }
        val current = root.resolve("app.log").toFile().also { it.writeText("next\n") }
        assertEquals("ok\n!\nnext\n", readJournalTail(current, previous, 10))
    }

    @Test
    fun boundedTailKeepsTheFullJournalPrivacyForAListSpanningTheReadWindow() {
        val current = root.resolve("app.log").toFile()
        val next = "INFO [App] next record"
        val listItem = "\"sample\""
        val rows = List(1_500) { "$listItem," }
        val tail = "$listItem,\n$listItem]\n$next"
        current.writeText((listOf("\"host\": [") + rows + tail).joinToString("\n"))
        assertEquals("<redacted>\n<redacted>\n$next", readJournalTail(current, null, tail.length.toLong()))
    }

    @Test
    fun boundedListsFollowTheSameContractForLegacyRecordSeparators() {
        val current = root.resolve("app.log").toFile()
        for (separator in listOf("\r", "\r\n")) {
            val item = "\"sample\","
            val tail = listOf(item, "INFO [App] ready").joinToString(separator)
            current.writeText((listOf("\"host\": [") + List(1_500) { item } + tail).joinToString(separator))
            assertEquals("<redacted>\nINFO [App] ready", readJournalTail(current, null, tail.length.toLong()))
        }
    }

    @Test
    fun maskingAnIncompleteFirstLineStillTracksItsKnownHeaderForTheNextRow() {
        val current = root.resolve("app.log").toFile()
        val tail = "host:\nsample\nINFO [App] ready"
        current.writeText("old diagnostic ".repeat(900) + tail)
        assertEquals("<redacted>\n<redacted>\nINFO [App] ready", readJournalTail(current, null, tail.length.toLong()))
    }

    @Test
    fun oneEarlyNonPaddingByteKeepsAnOmittedPrefixUnknown() {
        val current = root.resolve("mixed.log").toFile()
        java.io.RandomAccessFile(current, "rw").use {
            it.setLength(32_000)
            it.seek(2)
            it.writeByte('x'.code)
        }
        val result = LogTailReader.window(current, null, 100, separateRecords = true, proveSparsePrefix = true)
        assertEquals(true, result.mayHaveOmittedPrefix)
    }

    @Test
    fun aFullCurrentWindowOnlyOmitsAnOlderFileIfThatFileHasBytes() {
        val current = root.resolve("current.log").toFile().also { it.writeText("entry") }
        val previous = root.resolve("previous.log").toFile()
        fun omitted() = LogTailReader.window(current, previous, 5, separateRecords = true).mayHaveOmittedPrefix
        assertEquals(false, omitted())
        previous.createNewFile()
        assertEquals(false, omitted())
        previous.writeText("older")
        assertEquals(true, omitted())
    }

    @Test
    fun syntheticRotationSeparatorDoesNotTurnACompleteWindowIntoATruncatedOne() {
        val previous = root.resolve("previous.log").toFile().also { it.writeText("x".repeat(4_095)) }
        val current = root.resolve("app.log").toFile().also { it.writeText("plain") }
        val window = LogTailReader.window(current, previous, 4_100, separateRecords = true)
        assertEquals(false, window.mayHaveOmittedPrefix)
        assertEquals(4_101, window.text.toByteArray().size)
    }

    @Test
    fun anUnambiguousRecordWithinTheWindowReturnsNormally() {
        val previous = root.resolve("previous.log").toFile().also { it.writeText("x".repeat(9_000)) }
        val current = root.resolve("app.log").toFile()
        val tail = "INFO [App] connected\nINFO [App] ready"
        current.writeText("INFO [App] start\n$tail")
        assertEquals(tail, readJournalTail(current, previous, tail.length.toLong()))
    }
}
