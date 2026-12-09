package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkBrokerFramingTest {
    @Test
    fun `frame writer prefixes one bounded payload and reader returns its exact body`() {
        val output = FlushTrackingOutputStream()
        val payload = WindowsNetworkBrokerProtocol.encode(
            WindowsNetworkBrokerProtocol.Request.Health(
                UUID.randomUUID(),
                UUID.randomUUID(),
            ),
        )

        WindowsNetworkBrokerProtocol.writeFrame(DataOutputStream(output), payload)

        val bytes = output.toByteArray()
        val frameLength = ByteBuffer.wrap(bytes, 0, Int.SIZE_BYTES)
            .order(ByteOrder.BIG_ENDIAN)
            .int
        assertEquals(payload.size, frameLength)
        assertEquals(1, output.flushCalls)
        val decoded = WindowsNetworkBrokerProtocol.readFrame(
            DataInputStream(ByteArrayInputStream(bytes)),
        )
        assertEquals(payload.toList(), decoded.toList())
    }

    @Test
    fun `frame writer rejects empty and oversized payloads before writing`() {
        listOf(ByteArray(0), ByteArray(WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 1)).forEach { payload ->
            val output = ByteArrayOutputStream()

            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.writeFrame(DataOutputStream(output), payload)
            }

            assertTrue(output.toByteArray().isEmpty())
        }
    }

    @Test
    fun `frame reader rejects zero negative oversized and truncated frame lengths`() {
        listOf(0, -1, WindowsNetworkBrokerProtocol.MAX_FRAME_BYTES + 1).forEach { length ->
            val header = ByteBuffer.allocate(Int.SIZE_BYTES).order(ByteOrder.BIG_ENDIAN).putInt(length).array()

            assertThrows(IllegalArgumentException::class.java) {
                WindowsNetworkBrokerProtocol.readFrame(DataInputStream(ByteArrayInputStream(header)))
            }
        }

        assertThrows(EOFException::class.java) {
            WindowsNetworkBrokerProtocol.readFrame(DataInputStream(ByteArrayInputStream(byteArrayOf(0, 0))))
        }
        assertThrows(EOFException::class.java) {
            WindowsNetworkBrokerProtocol.readFrame(
                DataInputStream(ByteArrayInputStream(byteArrayOf(0, 0, 0, 3, 1, 2))),
            )
        }
    }

    private class FlushTrackingOutputStream : ByteArrayOutputStream() {
        var flushCalls = 0
        override fun flush() {
            flushCalls++
            super.flush()
        }
    }
}
