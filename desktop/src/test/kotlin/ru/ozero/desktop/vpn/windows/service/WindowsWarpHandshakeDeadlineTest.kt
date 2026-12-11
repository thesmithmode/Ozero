package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import java.io.IOException
import java.util.concurrent.CancellationException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpHandshakeDeadlineTest {
    private val tunnel = "ozero123456789"
    private val fresh = "last_handshake_time_sec=100\nerrno=0\n\n"
    private var nanos = 0L
    private var opens = 0
    private var closes = 0
    private val delays = mutableListOf<Long>()

    private fun backend(
        send: () -> Boolean = { true },
        cancelled: () -> Boolean = { false },
        receive: (Memory, Int, Int) -> Int,
    ): WindowsWarpTunnelServiceBackend {
        val handshake = WindowsWarpHandshake(
            open = { name ->
                assertEquals(tunnel, name)
                opens++
                object : WindowsWarpHandshake.Pipe {
                    override fun request() = send()
                    override fun read(buffer: Memory, offset: Int, remaining: Int) = receive(buffer, offset, remaining)
                    override fun close() {
                        closes++
                    }
                }
            },
            nanoTime = { nanos },
            epochSeconds = { 100L },
            sleep = {
                delays += it
                nanos += it * 1_000_000L
            },
            cancelled = cancelled,
        )
        return WindowsWarpTunnelServiceBackend(handshake = handshake)
    }

    private fun Memory.reply(value: String, offset: Int = 0): Int {
        val bytes = value.toByteArray(Charsets.US_ASCII)
        write(offset.toLong(), bytes, 0, bytes.size)
        return bytes.size
    }

    @Test
    fun `request rejection and invalid byte counts reopen the pipe before accepting a fresh response`() {
        val service = backend(send = { opens != 1 }) { memory, offset, remaining ->
            assertEquals(0, offset)
            when (opens) {
                1 -> error("A rejected request cannot be read")
                2 -> -1
                3 -> remaining + 1
                else -> memory.reply(fresh)
            }
        }
        assertTrue(service.awaitHandshake(tunnel, 100))
        assertEquals(listOf(100L, 100L, 100L), delays)
        assertEquals(4, opens)
        assertEquals(4, closes)
    }

    @Test
    fun `age limit includes thirty seconds and malformed errno never commits a usable timestamp`() {
        val replies = listOf(
            fresh.replace("100", "69"),
            fresh.replace("errno=0", "errno=00"),
            fresh.replace("errno=0", "errno=0\nextra=1"),
            fresh.replace("100", "10:"),
            fresh.replace("100", "70"),
        )
        val service = backend { memory, _, _ -> memory.reply(replies[opens - 1]) }
        assertTrue(service.awaitHandshake(tunnel, 69L))
        assertEquals(replies.size, closes)
        assertEquals(400_000_000L, nanos)
    }

    @Test
    fun `terminator at the exact buffer limit is accepted but an unterminated full buffer is discarded`() {
        val service = backend { memory, offset, remaining ->
            assertEquals(128 * 1024, remaining)
            assertEquals(0, offset)
            val suffix = "\n$fresh"
            memory.reply("x".repeat(remaining - suffix.length) + if (opens == 1) suffix.dropLast(1) + "x" else suffix)
        }
        assertTrue(service.awaitHandshake(tunnel, 90))
        assertEquals(2, closes)
        assertEquals(listOf(100L), delays)
    }

    @Test
    fun `one byte reads across both line feeds preserve offsets and recover from an empty read`() {
        var reads = 0
        val service = backend { memory, offset, remaining ->
            assertEquals(128 * 1024 - offset, remaining)
            if (reads++ == 0) 0 else memory.reply(fresh[offset].toString(), offset)
        }
        assertTrue(service.awaitHandshake(tunnel, 100))
        assertEquals(fresh.length + 1, reads)
        assertEquals(listOf(10L), delays)
        assertEquals(1, closes)
    }

    @Test
    fun `reply read at the deadline is discarded without sleeping or reopening`() {
        val service = backend { memory, _, _ ->
            nanos = 2_000_000_000L
            memory.reply(fresh)
        }
        assertFalse(service.awaitHandshake(tunnel, 100))
        assertTrue(delays.isEmpty())
        assertEquals(1, closes)
    }

    @Test
    fun `reply read one nanosecond before the deadline still confirms readiness`() {
        val service = backend { memory, _, _ ->
            nanos = 1_999_999_999L
            memory.reply(fresh)
        }
        assertTrue(service.awaitHandshake(tunnel, 100))
        assertTrue(delays.isEmpty())
        assertEquals(1, closes)
    }

    @Test
    fun `cancellation after a complete response takes precedence over success`() {
        val service = backend(cancelled = { closes > 0 }) { memory, _, _ -> memory.reply(fresh) }
        assertThrows(CancellationException::class.java) { service.awaitHandshake(tunnel, 90) }
        assertEquals(1, closes)
        assertTrue(delays.isEmpty())
    }

    @Test
    fun `interruption during a read closes the pipe restores interrupt and blocks the next open`() {
        val service = backend { _, _, _ -> throw InterruptedException() }
        try {
            assertThrows(CancellationException::class.java) { service.awaitHandshake(tunnel, 90) }
            assertTrue(Thread.currentThread().isInterrupted)
            assertThrows(CancellationException::class.java) { service.awaitHandshake(tunnel, 90) }
            assertEquals(1, opens)
            assertEquals(1, closes)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `IO failure closes the partial reply and does not retry within the same check`() {
        val service = backend { memory, offset, _ ->
            if (offset > 0) throw IOException("disconnected")
            memory.reply("last_handshake_time_sec=100\n")
        }
        assertFalse(service.awaitHandshake(tunnel, 90))
        assertEquals(1, closes)
        assertTrue(delays.isEmpty())
    }
}
