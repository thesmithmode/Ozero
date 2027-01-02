package ru.ozero.app.logging

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class JournalTailContractTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun carriageReturnOnlyRecordsStayOnOneLineAndZeroBudgetIsEmpty() {
        val archive = root.resolve("archive.log").toFile().also { it.writeText("old record") }
        val current = root.resolve("app.log").toFile().also { it.writeText("new record") }
        assertEquals("first record second record", sanitizeRecord("first record\rsecond record"))
        for (limit in listOf(-1L, 0L)) assertEquals("", readJournalTail(current, archive, limit))
        assertEquals("old record\nnew record", readJournalTail(current, archive, Long.MAX_VALUE))
    }

    @Test
    fun aTailCutInsideAFieldKeepsTheNextRecordWithoutReturningPartOfTheField() {
        val current = root.resolve("app.log").toFile()
        val next = "INFO [App] ready"
        val suffix = "example.test\n$next"
        current.writeText("old record\nhost=$suffix")
        assertEquals("<redacted>\n$next", readJournalTail(current, null, suffix.length.toLong()))
    }

    @Test
    fun aTailCutInsideAPlainRecordStillShowsItsRequestedTextAfterRotation() {
        val archive = root.resolve("archive.log").toFile().also { it.writeText("old ".repeat(1_100)) }
        val current = root.resolve("app.log").toFile()
        val wanted = "status ready\nINFO [App] next"
        current.writeText("context before the $wanted")
        assertEquals(wanted, readJournalTail(current, archive, wanted.length.toLong()))
    }
}
