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
    fun `MASQUE progress is informational and failures remain warnings`() {
        val lines = listOf(
            "2026/12/21 12:00:00 Connected to MASQUE server",
            "SOCKS proxy listening on 127.0.0.1:1234",
            "2026/12/21 19:25:28 MSK Establishing MASQUE connection to 192.0.2.1:443",
            "HTTP/2 mode enabled",
            "2026/12/21 19:25:54 MSK Using HTTP/2 endpoint 162.159.198.2:443",
            "Hint: l4-socks is faster for TCP-only SOCKS use cases.",
            "Failed to connect tunnel: timeout",
            "Error: Connected to MASQUE server failed",
        )
        val logged = mutableListOf<Pair<DesktopLogStore.Level, String>>()
        val logger = DesktopEngineOutputLogger("MASQUE") { level, _, message -> logged += level to message }
        val thread = logger.drain(ByteArrayInputStream(lines.joinToString("\n").toByteArray(StandardCharsets.UTF_8)))
        thread.join(2_000)
        assertFalse(thread.isAlive)
        assertEquals(lines, logged.map { it.second })
        assertEquals(
            List(6) { DesktopLogStore.Level.INFO } + List(2) { DesktopLogStore.Level.WARN },
            logged.map { it.first },
        )
    }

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
