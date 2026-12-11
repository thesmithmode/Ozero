package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpHandshakeTest {
    private val tunnel = "ozero123456789"
    private var elapsed = 0L
    private var opens = 0
    private var closes = 0

    private fun probe(
        cancelled: () -> Boolean = { false },
        reply: (Int) -> String?,
    ) = WindowsWarpHandshake(
        open = { name ->
            assertEquals(tunnel, name)
            val bytes = reply(++opens)?.toByteArray()
            bytes?.let {
                object : WindowsWarpHandshake.Pipe {
                    override fun request() = true
                    override fun read(buffer: Memory, offset: Int, remaining: Int): Int {
                        val count = minOf(remaining, 7, bytes.size - offset)
                        buffer.write(offset.toLong(), bytes, offset, count)
                        return count
                    }
                    override fun close() {
                        closes++
                    }
                }
            }
        },
        nanoTime = { elapsed * 1_000_000L },
        epochSeconds = { 100L },
        sleep = { elapsed += it },
        cancelled = cancelled,
    )

    private fun reply(seconds: String) = "private_key=redacted\nlast_handshake_time_sec=$seconds\nerrno=0\n\n"

    @Test
    fun `waits for new handshake after pipe startup and fragmented stale replies`() {
        val probe = probe {
            when (it) {
                1 -> null
                2 -> reply("0")
                3 -> reply("98")
                4 -> reply("101")
                else -> reply("99")
            }
        }

        assertTrue(probe.await(tunnel, 99))
        assertEquals(400L, elapsed)
        assertEquals(4, closes)
    }

    @Test
    fun `malformed duplicate stale and failed responses never confirm readiness`() {
        val samples = listOf(
            reply("69"),
            reply("-1"),
            reply(""),
            reply("99999999999999999999999"),
            reply("100").replace("errno=0", "errno=1"),
            "last_handshake_time_sec=100\n" + reply("99"),
            "last_handshake_time_sec=100\n\n",
            "errno=0\n\n",
        )
        val probe = probe { samples[(it - 1) % samples.size] }

        assertFalse(probe.await(tunnel, 1))
        assertEquals(2_000L, elapsed)
        assertEquals(opens, closes)
    }

    @Test
    fun `truncated reply is bounded and closes the pending pipe`() {
        assertFalse(probe { reply("100").trimEnd() }.await(tunnel, 90))
        assertEquals(2_000L, elapsed)
        assertEquals(1, closes)
    }

    @Test
    fun `caller cancellation closes a partially read pipe without another attempt`() {
        val probe = probe(cancelled = { elapsed >= 20 }) { "private_key=sensitive\n" }

        val failure = assertThrows(CancellationException::class.java) { probe.await(tunnel, 90) }

        assertFalse(failure.message.orEmpty().contains("sensitive"))
        assertEquals(20L, elapsed)
        assertEquals(1, closes)
        assertEquals(1, opens)
    }

    @Test
    fun `invalid names are rejected and missing pipe permissions leave readiness unverified`() {
        val probe = probe { throw SecurityException("access denied") }
        assertThrows(IllegalArgumentException::class.java) { probe.await("../other", 90) }
        assertEquals(0, opens)
        assertFalse(probe.await(tunnel, 90))
        assertEquals(1, opens)
    }
}
