package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.io.StringReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class FptnEventReaderTest {
    @Test
    fun `reads events at the limit and preserves subsequent events`() {
        val reader = BufferedReader(StringReader("abc\nnext\n"))

        assertEquals("abc", readBoundedFptnEvent(reader, 3))
        assertEquals("next", readBoundedFptnEvent(reader, 4))
        assertNull(readBoundedFptnEvent(reader, 4))
    }

    @Test
    fun `rejects input as soon as it exceeds the limit`() {
        val reader = BufferedReader(StringReader("abcd\n"))

        assertThrows(IllegalArgumentException::class.java) {
            readBoundedFptnEvent(reader, 3)
        }
        assertEquals('\n'.code, reader.read())
    }

    @Test
    fun `handles empty and unterminated events`() {
        val reader = BufferedReader(StringReader("\nlast"))

        assertEquals("", readBoundedFptnEvent(reader, 0))
        assertEquals("last", readBoundedFptnEvent(reader, 4))
        assertNull(readBoundedFptnEvent(reader, 4))
    }

    @Test
    fun `readiness wait returns a completed event`() {
        assertEquals("ready", awaitFptnEvent(1, TimeUnit.SECONDS) { "ready" })
    }

    @Test
    fun `readiness wait times out when event never arrives`() {
        val blocked = CountDownLatch(1)

        assertThrows(TimeoutException::class.java) {
            awaitFptnEvent(50, TimeUnit.MILLISECONDS) {
                blocked.await()
                "ready"
            }
        }
    }

    @Test
    fun `readiness wait propagates read errors`() {
        val error = IllegalStateException("read failed")

        val result = assertThrows(IllegalStateException::class.java) {
            awaitFptnEvent(1, TimeUnit.SECONDS) { throw error }
        }

        org.junit.jupiter.api.Assertions.assertSame(error, result)
    }

    @Test
    fun `rejects negative limits`() {
        val reader = BufferedReader(StringReader("event"))

        assertThrows(IllegalArgumentException::class.java) {
            readBoundedFptnEvent(reader, -1)
        }
        assertEquals('e'.code, reader.read())
    }

    @Test
    fun `accepts carriage return followed by newline`() {
        val reader = BufferedReader(StringReader("ok\r\n"))

        assertEquals("ok", readBoundedFptnEvent(reader, 3))
    }
}
