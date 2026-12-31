package ru.ozero.app.logging

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

class LogRecordAppendTest {

    @TempDir lateinit var tmp: File

    @Test
    fun `a writer opened before another process appends does not overwrite its record`() {
        val log = File(tmp, "ozero.log")
        log.writeText("previous\n")
        val outer = object : CharSequence by "outer\n" {
            override fun toString(): String {
                // Complete a second descriptor's write before the first one emits its bytes.
                log.appendLogRecord("peer\n")
                return "outer\n"
            }
        }

        log.appendLogRecord(outer)

        assertEquals(listOf("previous", "peer", "outer"), log.readLines())
    }
}
