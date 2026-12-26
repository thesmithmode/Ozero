package ru.ozero.desktop

import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class InstalledWindowsPacketSmokeTest {
    @Test
    fun `controlled datagram produces a valid reversed IPv4 UDP reply`() {
        val request = outbound()
        val reply = InstalledWindowsPacketSmoke.replyFor(request, 40_001)
        assertNotNull(reply)
        val response = checkNotNull(reply)
        assertArrayEquals(request.copyOfRange(12, 16), response.copyOfRange(16, 20))
        assertArrayEquals(request.copyOfRange(16, 20), response.copyOfRange(12, 16))
        val fields = ByteBuffer.wrap(response)
        assertEquals(19_671, fields.getShort(20).toInt() and 0xffff)
        assertEquals(40_001, fields.getShort(22).toInt() and 0xffff)
        assertArrayEquals(request.copyOfRange(28, request.size), response.copyOfRange(28, response.size))
        assertEquals(0xffff, foldedHeaderSum(response))
    }

    @Test
    fun `unrelated or malformed datagrams cannot satisfy installed probe`() {
        val mutations = listOf<(ByteArray) -> Unit>(
            { it[0] = 0x46 },
            { it[9] = 6 },
            { it[12] = 11 },
            { it[16] = 1 },
            { it[7] = 1 },
            { it[20] = 0 },
            { it[23] = 0 },
            { it[25] = 0 },
            { it[it.lastIndex] = 0 },
            { it[3] = 0 },
        )
        for (mutate in mutations) {
            val packet = outbound()
            mutate(packet)
            assertNull(InstalledWindowsPacketSmoke.replyFor(packet, 40_001))
        }
        assertNull(InstalledWindowsPacketSmoke.replyFor(byteArrayOf(0x45), 40_001))
    }

    @Test
    fun `FPTN replies target its own service adapter address`() {
        val request = outbound()
        byteArrayOf(10, 0, 0, 1).copyInto(request, destinationOffset = 12)
        assertNull(InstalledWindowsPacketSmoke.replyFor(request, 40_001))
        val response = checkNotNull(InstalledWindowsPacketSmoke.replyFor(request, 40_001, "10.0.0.1"))
        assertArrayEquals(byteArrayOf(10, 0, 0, 1), response.copyOfRange(16, 20))
        assertEquals(0xffff, foldedHeaderSum(response))
    }

    @Test
    fun `cleanup tries both leases and preserves both failures`() {
        val events = mutableListOf<String>()
        val routeFailure = IllegalStateException("route cleanup")
        val packetFailure = IllegalStateException("packet cleanup")
        val failure = assertThrows(IllegalStateException::class.java) {
            closePacketSmokeLeases(
                AutoCloseable {
                    events += "routes"
                    throw routeFailure
                },
                AutoCloseable {
                    events += "packet"
                    throw packetFailure
                },
            )
        }
        assertSame(routeFailure, failure)
        assertEquals(listOf(packetFailure), failure.suppressed.toList())
        assertEquals(listOf("routes", "packet"), events)
    }

    private fun outbound(): ByteArray {
        val payload = "OZERO_WINDOWS_PACKET_PROBE".toByteArray(Charsets.US_ASCII)
        return ByteArray(payload.size + 28).also { bytes ->
            val data = ByteBuffer.wrap(bytes)
            data.put(0x45.toByte()).put(0).putShort(bytes.size.toShort()).putShort(0).putShort(0)
            data.put(64).put(17).putShort(0)
            data.put(byteArrayOf(10, 88, 0, 2))
            data.put(byteArrayOf(203.toByte(), 0, 113, 23))
            data.putShort(40_001.toShort()).putShort(19_671).putShort((payload.size + 8).toShort()).putShort(0)
            data.put(payload)
        }
    }

    private fun foldedHeaderSum(bytes: ByteArray): Int {
        var sum = 0
        for (offset in 0 until 20 step 2) {
            sum += ((bytes[offset].toInt() and 0xff) shl 8) or (bytes[offset + 1].toInt() and 0xff)
        }
        while (sum ushr 16 != 0) sum = (sum and 0xffff) + (sum ushr 16)
        return sum
    }
}
