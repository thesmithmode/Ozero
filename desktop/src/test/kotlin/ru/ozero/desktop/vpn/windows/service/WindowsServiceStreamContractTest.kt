package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsServiceStreamContractTest {
    @Test
    fun invalidWriteSlicesAreRejectedBeforeAnyPartialWrite() {
        var calls = 0
        val output = WindowsNetworkPipeOutputStream { _, _, count ->
            calls++
            count
        }
        val buffer = ByteArray(20_000)
        val slices = listOf(-1 to 1, 0 to -1, 20_001 to 0, 1 to 20_000, Int.MAX_VALUE to 1)
        for ((offset, length) in slices) {
            assertThrows(IndexOutOfBoundsException::class.java) { output.write(buffer, offset, length) }
        }
        output.write(buffer, buffer.size, 0)
        assertEquals(0, calls)
    }

    @Test
    fun inconsistentByteCountsNeverAdvancePastTheRequestedChunk() {
        val buffer = ByteArray(20_000)
        val output = WindowsNetworkPipeOutputStream { _, _, count -> count + 1 }
        assertThrows(IllegalStateException::class.java) { output.write(buffer) }
        for (count in listOf(-1, 5)) {
            val input = WindowsNetworkPipeInputStream { _, _, _ -> count }
            assertThrows(IllegalStateException::class.java) { input.read(buffer, 8, 4) }
        }
    }

    @Test
    fun partialWritesRemainBoundedAndPreserveTheOriginalSlice() {
        val buffer = ByteArray(40_000) { it.toByte() }
        val received = java.io.ByteArrayOutputStream()
        val writes = mutableListOf<Pair<Int, Int>>()
        val stream = WindowsNetworkPipeOutputStream { bytes, offset, length ->
            writes += offset to length
            val count = minOf(length, 10_000)
            received.write(bytes, offset, count)
            count
        }
        stream.write(buffer, 9, 30_001)
        assertEquals(listOf(9 to 16_384, 10_009 to 16_384, 20_009 to 10_001, 30_009 to 1), writes)
        assertEquals(buffer.slice(9..30_009), received.toByteArray().toList())
    }
}
