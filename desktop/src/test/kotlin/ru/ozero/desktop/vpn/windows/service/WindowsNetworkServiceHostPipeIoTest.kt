package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceHostPipeIoTest {
    @Test
    fun `pipe input adapter reads unsigned bytes buffers and EOF`() {
        val inputBytes = byteArrayOf(0xff.toByte(), 4, 5)
        var position = 0
        val input = WindowsNetworkPipeInputStream { buffer, offset, length ->
            val count = minOf(length, inputBytes.size - position)
            inputBytes.copyInto(buffer, offset, position, position + count)
            position += count
            count
        }

        assertEquals(255, input.read())
        val output = ByteArray(4)
        assertEquals(2, input.read(output, 1, 2))
        assertEquals(0, input.read(output, 0, 0))
        assertEquals(4, output[1].toInt())
        assertEquals(5, output[2].toInt())
        assertEquals(-1, input.read())
    }

    @Test
    fun `pipe input adapter validates buffer ranges before reading`() {
        val input = WindowsNetworkPipeInputStream { _, _, _ -> error("read must not run for invalid ranges") }

        assertThrows(IndexOutOfBoundsException::class.java) { input.read(byteArrayOf(1), -1, 1) }
        assertThrows(IndexOutOfBoundsException::class.java) { input.read(byteArrayOf(1), 0, 2) }
        assertThrows(IndexOutOfBoundsException::class.java) { input.read(byteArrayOf(1), 2, -1) }
    }

    @Test
    fun `pipe output adapter retries partial writes and splits large writes`() {
        val written = ByteArrayOutputStream()
        val requestedChunkSizes = mutableListOf<Int>()
        val output = WindowsNetworkPipeOutputStream { buffer, offset, length ->
            requestedChunkSizes += length
            val count = minOf(4, length)
            written.write(buffer, offset, count)
            count
        }
        val payload = ByteArray(16 * 1024 + 3) { (it % 127).toByte() }

        output.write(payload, 0, payload.size)
        output.write(0xfe)

        assertTrue(requestedChunkSizes.all { it in 1..16 * 1024 })
        assertTrue(requestedChunkSizes.count { it == 16 * 1024 } >= 1)
        assertEquals(payload.toList() + 0xfe.toByte(), written.toByteArray().toList())
    }

    @Test
    fun `pipe output adapter rejects a native write that makes no progress`() {
        val output = WindowsNetworkPipeOutputStream { _, _, _ -> 0 }

        val failure = assertThrows(IllegalStateException::class.java) {
            output.write(byteArrayOf(1), 0, 1)
        }

        assertTrue(failure.message.orEmpty().contains("no progress"))
    }
}
