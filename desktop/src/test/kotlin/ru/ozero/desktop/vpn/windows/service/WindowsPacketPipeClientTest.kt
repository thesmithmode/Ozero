package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import com.sun.jna.WString
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsPacketPipeClientTest {
    @Test
    fun `client verifies SCM server before sending fixed lease identifier`() {
        val api = Api()
        val id = UUID.randomUUID()
        val channel = WindowsNetworkBrokerClient.PipeConnection.openPacket(api, id, requireWindows = false)
        assertTrue(api.verified)
        val input = DataInputStream(api.bytes.toByteArray().inputStream())
        assertEquals(id, UUID(input.readLong(), input.readLong()))
        assertEquals(0, input.available())
        channel.close()
        channel.release()
        channel.release()
        assertEquals(1, api.cancels)
        assertEquals(1, api.closes)
    }

    @Test
    fun `untrusted service receives no identifier and failed handle cleanup is retained`() {
        val api = Api().apply {
            rejectServer = true
            failCloseOnce = true
        }
        val failure = assertThrows(WindowsPacketStartFailure::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.openPacket(api, UUID.randomUUID(), requireWindows = false)
        }
        assertEquals(0, api.bytes.size())
        assertFalse(api.verified)
        failure.retained.close()
        assertEquals(2, api.closes)
    }

    @Test
    fun `packet client rejects a negative authentication acknowledgement`() {
        val api = Api().apply { readyByte = 0 }
        assertThrows(IllegalStateException::class.java) {
            WindowsNetworkBrokerClient.PipeConnection.openPacket(api, UUID.randomUUID(), requireWindows = false)
        }
        assertEquals(1, api.cancels)
        assertEquals(1, api.closes)
    }

    private class Api : WindowsNetworkBrokerClient.Api() {
        private val handle = Pointer.createConstant(123)
        val bytes = ByteArrayOutputStream()
        var verified = false
        var rejectServer = false
        var failCloseOnce = false
        var closes = 0
        var cancels = 0
        var readyByte: Byte = 1

        override fun waitNamedPipe(name: WString, timeout: Int): Int {
            assertEquals("\\\\.\\pipe\\OzeroNetworkPacket", name.toString())
            return 1
        }
        override fun createFile(
            name: WString,
            access: Int,
            share: Int,
            security: Pointer?,
            creation: Int,
            flags: Int,
            template: Pointer?,
        ): Pointer {
            assertEquals(0x40000000, flags)
            return handle
        }
        override fun verifyServiceServer(pipe: Pointer, onStage: (String) -> Unit) {
            check(!rejectServer) { "untrusted" }
            verified = true
        }
        override fun newPacketIo(handle: Pointer): WindowsPacketDuplexIo {
            assertTrue(verified)
            return object : WindowsPacketDuplexIo {
                override val input: InputStream = ByteArrayInputStream(byteArrayOf())
                override val output: OutputStream = bytes
                override fun read(buffer: ByteArray, offset: Int, length: Int, timeoutMillis: Long): Int {
                    buffer[offset] = readyByte
                    return 1
                }
                override fun cancel() {
                    cancels++
                }
                override fun close() = Unit
            }
        }
        override fun closePacketHandle(handle: Pointer) {
            closes++
            if (failCloseOnce) {
                failCloseOnce = false
                error("busy")
            }
        }
    }
}
