package ru.ozero.app.logging

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JournalPrivacyBoundaryTest {
    @TempDir lateinit var dir: File

    @Test
    fun tinyTailKeepsAPublicSuffixOnlyWhenItsHeaderIsKnown() {
        val current = File(dir, "current")
        val suffix = "visible\nINFO [app] ready"
        val budget = suffix.length.toLong()
        current.writeText("one long prefix $suffix")
        assertEquals(suffix, readJournalTail(current, null, budget))
        assertEquals("", readJournalTail(current, null, 0))

        current.writeText("x".repeat(5000) + suffix)
        assertEquals("<redacted>\nINFO [app] ready", readJournalTail(current, null, budget))
        current.writeText("x".repeat(5000) + "\nshort prefix $suffix")
        assertEquals(suffix, readJournalTail(current, null, budget))
    }

    @Test
    fun rotatedJournalKeepsASingleRecordBoundaryAndRedactsFoldedCredentials() {
        val older = File(dir, "previous")
        val current = File(dir, "current")
        for (ending in listOf("", "\n")) {
            older.writeText("INFO [app] start$ending")
            current.writeText("INFO [app] ready")
            assertEquals("INFO [app] start\nINFO [app] ready", readJournalTail(current, older, 256))

            older.writeText("Authorization:$ending")
            for (scheme in listOf("bAsIc", "bEaReR")) {
                current.writeText("  $scheme\n  sample-value\nINFO [app] ready")
                val tail = readJournalTail(current, older, 256)
                assertFalse("sample-value" in tail)
                assertTrue(tail.endsWith("\nINFO [app] ready"))
            }
        }
        current.writeText("")
        older.writeText("INFO [app] start")
        assertEquals("INFO [app] start", readJournalTail(current, older, 256))
    }

    @Test
    fun carriageReturnCannotSplitARecordOrExposeItsContinuation() {
        val record = sanitizeRecord("Authorization:\r  Basic\r  sample-value\rINFO [app] ready")
        assertFalse("sample-value" in record)
        assertFalse('\r' in record)
        assertFalse('\n' in record)
        assertTrue(record.endsWith("INFO [app] ready"))
    }

    @Test
    fun newFieldAfterAnUnfinishedHostArrayStartsANewRecord() {
        val journal = sanitizeJournal("\"host\": [\n  \"one.invalid\",\n  \"two.invalid\"\n\"status\": 200")
        assertFalse("one.invalid" in journal)
        assertFalse("two.invalid" in journal)
        assertTrue(journal.endsWith("\"status\": 200"))
    }
}
