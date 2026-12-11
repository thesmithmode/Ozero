package ru.ozero.enginetgwss

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException

class WarpSocksUdpAddressValidationBoundaryTest {
    @Test
    fun `nonzero loopback endpoint is retained for UDP`() {
        val response = udpReply(address = byteArrayOf(127, 0, 0, 2), port = 5353)

        assertArrayEquals(response, WarpSocksRelay.readResponse(input(response), command = 3))
    }

    @Test
    fun `zero port and non-loopback relay are rejected`() {
        val zeroPort = udpReply(address = byteArrayOf(127, 0, 0, 1), port = 0)
        val nonLoopback = udpReply(address = byteArrayOf(192.toByte(), 0, 2, 1), port = 5353)

        assertThrows(IOException::class.java) {
            WarpSocksRelay.readResponse(input(zeroPort), command = 3)
        }
        assertThrows(IOException::class.java) {
            WarpSocksRelay.readResponse(input(nonLoopback), command = 3)
        }
    }

    private fun udpReply(address: ByteArray, port: Int): ByteArray = byteArrayOf(
        5, 0, 0, 1,
        *address,
        (port shr 8).toByte(), port.toByte(),
    )

    private fun input(bytes: ByteArray) = DataInputStream(ByteArrayInputStream(bytes))
}
