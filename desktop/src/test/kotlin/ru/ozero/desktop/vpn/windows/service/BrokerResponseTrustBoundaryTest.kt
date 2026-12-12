package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.Response

class BrokerResponseTrustBoundaryTest {
    private val requestId = UUID.randomUUID()
    private val protocol = WindowsNetworkBrokerProtocol

    @Test
    fun `only the expected response envelope is accepted for a process status`() {
        val response = Response(requestId, true, processExitCode = 0)
        val valid = protocol.encode(response)
        val malformed = listOf(
            valid.clone().apply { this[0] = 0 } to "Invalid broker response signature",
            valid.clone().apply { this[4] = 1 } to "Unsupported broker response",
            valid.clone().apply { this[6] = 0 } to "Unsupported broker response",
            valid + byteArrayOf(0) to "Trailing data in broker response",
            valid.copyOf(protocol.MAX_FRAME_BYTES + 1) to "Broker response frame is too large",
        )
        for ((bytes, reason) in malformed) {
            val failure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeResponse(bytes) }
            assertEquals(reason, failure.message)
        }
        assertEquals(response, protocol.decodeResponse(valid))
    }

    @Test
    fun `a negative acknowledgement must use a nonzero unsigned byte error`() {
        for (code in listOf(Int.MIN_VALUE, -1, 0, 256, Int.MAX_VALUE)) {
            val encoded = protocol.encode(Response(requestId, false, code))
            val failure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeResponse(encoded) }
            assertEquals("Invalid broker error code", failure.message)
        }
        for (code in listOf(1, 255)) {
            val response = Response(requestId, false, code)
            assertEquals(response, protocol.decodeResponse(protocol.encode(response)))
        }
    }

    @Test
    fun `declared string length is bounded before any attempt to consume the field`() {
        val frame = protocol.encode(Response(requestId, true))
        val stringLengthOffset = frame.size - Short.SIZE_BYTES - 1
        for (length in listOf(65, 65535)) {
            val bytes = ByteBuffer.wrap(frame.clone()).putShort(stringLengthOffset, length.toShort()).array()
            val failure = assertThrows(IllegalArgumentException::class.java) { protocol.decodeResponse(bytes) }
            assertEquals("Broker string is too long", failure.message)
        }
        assertThrows(IllegalArgumentException::class.java) {
            protocol.encode(Response(requestId, true, tunnelInterfaceName = "é".repeat(33)))
        }
    }

    @Test
    fun `out of range body lengths leave the next correctly framed response untouched`() {
        val payload = protocol.encode(Response(requestId, true, processExitCode = 41))
        val bytes = ByteBuffer.allocate(4 + payload.size).putInt(payload.size).put(payload).array()
        val input = DataInputStream(bytes.inputStream())
        for (size in listOf(-1, 0, protocol.MAX_FRAME_BYTES + 1)) {
            assertThrows(IllegalArgumentException::class.java) { protocol.readFrameBody(input, size) }
            assertEquals(bytes.size, input.available())
        }
        assertEquals(41, protocol.decodeResponse(protocol.readFrame(input)).processExitCode)
        assertEquals(0, input.available())
    }

    @Test
    fun `matching process numbers cannot establish trust with an invalid PID or extra arguments`() {
        val image = "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"
        for (pid in listOf(0, -1, Int.MIN_VALUE)) {
            assertFalse(WindowsNetworkBrokerClient.isTrustedServiceIdentity(pid, pid, 4, image, image))
        }
        assertTrue(WindowsNetworkBrokerClient.isTrustedServiceIdentity(41, 41, 4, image.uppercase(), image))
        for (candidate in listOf("$image ", "$image --debug", image.replace("\"", ""))) {
            assertFalse(WindowsNetworkBrokerClient.isTrustedServiceIdentity(41, 41, 4, candidate, image))
        }
    }

    @Test
    fun `service configuration reads the aligned executable pointer instead of the adjacent load group`() {
        val command = "\"C:\\Program Files\\Ozero\\Ozero.exe\" --windows-network-service"
        Memory(256).use { buffer ->
            buffer.clear()
            Memory((command.length + 1L) * Native.WCHAR_SIZE).use { value ->
                value.setWideString(0, command)
                val expectedOffset = if (Native.POINTER_SIZE == 8) 16 else 12
                buffer.setPointer(expectedOffset.toLong(), value)
                val config = WindowsBrokerServiceConfig(buffer)
                config.read()
                assertEquals(expectedOffset, config.binaryPathOffset())
                assertEquals(command, config.binaryPath?.getWideString(0))
            }
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    fun `default pipe open on a foreign platform fails before any native call`() {
        val stages = mutableListOf<String>()
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.open(stages::add)
        }
        assertEquals("Windows network service is available only on Windows", failure.message)
        assertTrue(stages.isEmpty())
    }

    @Test
    fun `submillisecond budget never becomes an unbounded native wait`() {
        var clock = 0L
        val failure = assertThrows(IllegalStateException::class.java) {
            WindowsPipeAvailability.await(
                timeoutMillis = 1,
                nowNanos = { clock.also { clock += 1 } },
                wait = { error("zero timeout must not be passed to Windows") },
            )
        }
        assertTrue(failure.message.orEmpty().contains("Win32 error 2"))
    }

    @Test
    fun `interruption during a transient pipe restart prevents another wait`() {
        var attempts = 0
        try {
            assertThrows(InterruptedException::class.java) {
                WindowsPipeAvailability.await(
                    timeoutMillis = 1_000,
                    wait = {
                        attempts++
                        Thread.currentThread().interrupt()
                        WindowsPipeWaitResult(false, 2)
                    },
                )
            }
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, attempts)
    }
}
