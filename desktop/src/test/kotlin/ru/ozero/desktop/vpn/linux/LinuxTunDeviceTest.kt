package ru.ozero.desktop.vpn.linux

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class LinuxTunDeviceTest {
    @Test
    fun `packet reads reuse the staging buffer and return stable packet arrays`() {
        val calls = FakeLinuxTunCalls()
        val device = LinuxTunDevice("ozero-test", 4, calls)

        val firstPacket = requireNotNull(device.readPacket())
        val secondPacket = requireNotNull(device.readPacket())

        assertSame(calls.readBuffers[0], calls.readBuffers[1])
        assertNotSame(firstPacket, secondPacket)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), firstPacket)
        assertArrayEquals(byteArrayOf(2, 3, 4, 5), secondPacket)
    }

    private class FakeLinuxTunCalls : LinuxTunCalls {
        val readBuffers = mutableListOf<ByteArray>()
        private var sequence = 0

        override fun read(descriptor: Int, packet: ByteArray, length: Int): Int {
            sequence++
            readBuffers += packet
            repeat(4) { index -> packet[index] = (sequence + index).toByte() }
            return 4
        }

        override fun write(descriptor: Int, packet: ByteArray, length: Int): Int = length

        override fun close(descriptor: Int): Int = 0
    }
}
