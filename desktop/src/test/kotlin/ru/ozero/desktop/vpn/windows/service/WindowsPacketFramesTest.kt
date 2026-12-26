package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WindowsPacketFramesTest {
    @Test
    fun `IPv4 and IPv6 frames preserve packet boundaries and clean EOF`() {
        val ipv4 = ipv4(20)
        val ipv6 = ipv6(65_535)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            WindowsPacketFrames.write(output, ipv4)
            WindowsPacketFrames.write(output, ipv6)
        }
        DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use { input ->
            assertArrayEquals(ipv4, WindowsPacketFrames.read(input))
            assertArrayEquals(ipv6, WindowsPacketFrames.read(input))
            assertNull(WindowsPacketFrames.read(input))
        }
    }

    @Test
    fun `truncated and oversized frames are rejected before accepting packet data`() {
        val headers = listOf(
            byteArrayOf(0),
            byteArrayOf(0, 0, 0, 0),
            byteArrayOf(0, 1, 0, 0),
            byteArrayOf(-1, -1, -1, -1),
            byteArrayOf(0, 0, 0, 20, 0x45),
        )
        for (frame in headers) {
            assertThrows(IOException::class.java) {
                WindowsPacketFrames.read(DataInputStream(ByteArrayInputStream(frame)))
            }
        }
    }

    @Test
    fun `malformed IP packets are rejected in both directions`() {
        val malformed = listOf(
            byteArrayOf(),
            byteArrayOf(0x45),
            ipv4(20).apply { this[0] = 0x44 },
            ipv4(20).apply { this[3] = 19 },
            ipv6(40).apply { this[5] = 1 },
            ByteArray(40).apply { this[0] = 0x70 },
            ByteArray(65_536),
        )
        for (packet in malformed) {
            assertThrows(IOException::class.java) {
                WindowsPacketFrames.write(DataOutputStream(ByteArrayOutputStream()), packet)
            }
            if (packet.size in 1..65_535) {
                val frame = ByteArrayOutputStream().also { bytes ->
                    DataOutputStream(bytes).use { output ->
                        output.writeInt(packet.size)
                        output.write(packet)
                    }
                }.toByteArray()
                assertThrows(IOException::class.java) {
                    WindowsPacketFrames.read(DataInputStream(ByteArrayInputStream(frame)))
                }
            }
        }
    }

    private fun ipv4(size: Int) = ByteArray(size).apply {
        this[0] = 0x45
        this[2] = (size ushr 8).toByte()
        this[3] = size.toByte()
    }

    private fun ipv6(size: Int) = ByteArray(size).apply {
        this[0] = 0x60
        val payload = size - 40
        this[4] = (payload ushr 8).toByte()
        this[5] = payload.toByte()
    }
}
