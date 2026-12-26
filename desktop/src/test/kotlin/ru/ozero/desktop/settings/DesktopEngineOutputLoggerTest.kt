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
        val messages = logged.map { it.second }
        listOf(0, 3, 5, 6, 7).forEach { assertEquals(lines[it], messages[it]) }
        listOf(1, 2, 4).forEach { index ->
            assertTrue(messages[index].contains("srv#"))
            assertFalse(messages[index].contains(lines[index].substringAfterLast(' ')))
        }
        assertTrue(messages[2].startsWith("2026/12/21 19:25:28 MSK"))
        assertEquals(
            List(6) { DesktopLogStore.Level.INFO } + List(2) { DesktopLogStore.Level.WARN },
            logged.map { it.first },
        )
    }

    @Test
    fun `MASQUE output hides IPv6 endpoints URLs paths and credentials`() {
        val messages = mutableListOf<String>()
        val line = "sendmsg udp [2001:db8::1]:443 to 2001:db8::2 failed network is unreachable " +
            "https://private.example/path /tmp/private.json token=secret"
        val logger = DesktopEngineOutputLogger("MASQUE") { _, _, message -> messages += message }
        val thread = logger.drain(ByteArrayInputStream(line.toByteArray(StandardCharsets.UTF_8)))
        thread.join(2_000)
        assertFalse(thread.isAlive)
        val recorded = messages.single()
        listOf("2001:db8::1", "2001:db8::2", "private.example", "/tmp/private.json", "secret").forEach {
            assertFalse(recorded.contains(it))
        }
        assertTrue(recorded.contains("network is unreachable"))
    }

    @Test
    fun `FPTN readiness receives the original endpoint but diagnostics contain no private values`() {
        val logged = mutableListOf<String>()
        val readiness = mutableListOf<String>()
        val line = "SOCKS ready 192.0.2.11:1080 peer=private.example:443 token=secret /tmp/private.json"
        val logger = DesktopEngineOutputLogger("FPTN") { _, _, message -> logged += message }
        val reader = logger.drain(ByteArrayInputStream(line.toByteArray()), readiness::add)
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertEquals(listOf(line), readiness)
        val safe = logged.single()
        assertTrue(safe.startsWith("SOCKS ready srv#"))
        listOf("192.0.2.11", "private.example", "secret", "/tmp/private.json").forEach {
            assertFalse(safe.contains(it))
        }
    }

    @Test
    fun `drain hides wrapped FPTN fragments without changing readiness input or retaining stream state`() {
        val logged = mutableListOf<String>()
        val forwarded = mutableListOf<String>()
        val logger = DesktopEngineOutputLogger("FPTN") { _, _, message -> logged += message }
        val lines = listOf(
            "Cookie: session=fptnb:QUJD",
            " REVGR0hJ SktMTU5P UFFSU1RV",
            "",
            " WXo=; password=fixture",
            "HTTP 503 retry=3",
            "https://example.invalid/?token=fptn: YW",
            " Jj",
        )
        val reader = logger.drain(lines.joinToString("\r\n").byteInputStream(), forwarded::add)
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertEquals(lines.map { it.trim() }.filter { it.isNotEmpty() }, forwarded)
        val hidden = "<redacted-uri>"
        assertEquals(listOf(hidden, hidden, hidden, "HTTP 503 retry=3", hidden, hidden), logged)

        val next = logger.drain("ready".byteInputStream())
        next.join(2_000)
        assertFalse(next.isAlive)
        assertEquals("ready", logged.last())
    }

    @Test
    fun `a truncated line can hide a token prefix after the capture limit`() {
        val logged = mutableListOf<String>()
        val logger = DesktopEngineOutputLogger("FPTN") { _, _, message -> logged += message }
        val input = " ".repeat(2_049) + "fptn:QUJD\nREVGR0hJ\nSktMTU5P==\nretry=2"
        val reader = logger.drain(input.byteInputStream())
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertEquals(listOf("<redacted-uri>", "<redacted-uri>", "retry=2"), logged)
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
        assertEquals("<redacted-token> [строка усечена]", logged.last().third)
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
    fun `native protocol mode never records raw output and ignores truncated markers`() {
        val recorded = mutableListOf<String>()
        val forwarded = mutableListOf<String>()
        var finished = false
        val logger = DesktopEngineOutputLogger("OPERA") { _, _, line -> recorded += line }
        val input = "complete\n" + "x".repeat(3000) + "\nlast"
        val reader = logger.drainProtocol(ByteArrayInputStream(input.toByteArray()), {
            finished = true
        }, forwarded::add)
        reader.join(2_000)
        assertFalse(reader.isAlive)
        assertTrue(finished)
        assertEquals(listOf("complete", "last"), forwarded)
        assertTrue(recorded.isEmpty())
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
