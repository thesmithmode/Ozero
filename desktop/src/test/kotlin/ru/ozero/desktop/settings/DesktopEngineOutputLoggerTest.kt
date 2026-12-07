package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopEngineOutputLoggerTest {
    @Test
    fun `records bounded lines and forwards every nonempty line`() {
        val logged = mutableListOf<Triple<DesktopLogStore.Level, String, String>>()
        val forwarded = mutableListOf<String>()
        val longLine = "x".repeat(3_000)
        val logger = DesktopEngineOutputLogger("sing-box") { level, component, message ->
            logged += Triple(level, component, message)
        }

        val thread = logger.drain(
            ByteArrayInputStream(" first line \n\n$longLine".toByteArray(StandardCharsets.UTF_8)),
            forwarded::add,
        )
        thread.join(2_000)

        assertFalse(thread.isAlive)
        assertTrue(thread.isDaemon)
        assertEquals(listOf("first line", longLine.take(2_048)), forwarded)
        assertEquals(2, logged.size)
        assertEquals(DesktopLogStore.Level.WARN, logged.first().first)
        assertEquals("sing-box", logged.first().second)
        assertEquals("first line", logged.first().third)
        assertEquals("x".repeat(2_048) + " [строка усечена]", logged.last().third)
    }

    @Test
    fun `limits recorded output without stopping stream consumption`() {
        val logged = mutableListOf<String>()
        val forwarded = mutableListOf<String>()
        val input = (1..130).joinToString("\n") { "line-$it" }
        val logger = DesktopEngineOutputLogger("opera") { _, _, message -> logged += message }

        val thread = logger.drain(ByteArrayInputStream(input.toByteArray(StandardCharsets.UTF_8)), forwarded::add)
        thread.join(2_000)

        assertFalse(thread.isAlive)
        assertEquals(130, forwarded.size)
        assertEquals(120, logged.size)
        assertEquals("line-1", logged.first())
        assertEquals("line-120", logged.last())
    }

    @Test
    fun `closed process stream is contained by the daemon reader`() {
        val logged = mutableListOf<String>()
        val logger = DesktopEngineOutputLogger("sing-box") { _, _, message -> logged += message }
        val closedStream = object : InputStream() {
            override fun read(): Int = throw IOException("Stream closed")
        }

        val thread = logger.drain(closedStream)
        thread.join(2_000)

        assertFalse(thread.isAlive)
        assertTrue(thread.isDaemon)
        assertTrue(logged.isEmpty())
    }
}
