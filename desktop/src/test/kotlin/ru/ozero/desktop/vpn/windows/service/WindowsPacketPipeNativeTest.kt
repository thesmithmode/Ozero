package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Pointer
import java.nio.ByteBuffer
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsPacketPipeNativeTest {
    private val owner = WindowsPipeCaller("S-1-5-21-100", 1, 123, true)
    private val id = UUID.randomUUID()

    @Test
    fun `packet pipe uses a fixed endpoint and rejects foreign pid before impersonation`() {
        val native = NativeFake(id)
        val session = WindowsNetworkServiceHost.WinApi(native).openPacketPipe(owner)
        assertTrue(session.accept { false })
        assertEquals(id, session.readLeaseId { false })
        assertThrows(IllegalArgumentException::class.java) { session.authenticate() }
        assertFalse(native.impersonated)
        session.abort()
        session.close()
        session.close()
        assertEquals(1, native.closeCount)
        assertEquals(1, native.disconnectCount)
    }

    @Test
    fun `cancel failure is retryable and cancelled handshake never reads payload`() {
        val native = NativeFake(id).apply { failCancelOnce = true }
        val session = WindowsNetworkServiceHost.WinApi(native).openPacketPipe(owner)
        assertEquals(null, session.readLeaseId { true })
        assertEquals(0, native.readCount)
        assertThrows(IllegalStateException::class.java) { session.abort() }
        session.close()
        assertEquals(1, native.closeCount)
    }

    @Test
    fun `direct flow pipe retains overlapped IO and rejects an unrelated client`() {
        val name = "\\\\.\\pipe\\OzeroNetworkDirect-$id"
        val native = NativeFake(id, name)
        val session = WindowsNetworkServiceHost.WinApi(native).openPacketPipe(owner, name)
        assertTrue(session.accept { false })
        assertEquals(id, session.readLeaseId { false })
        assertThrows(IllegalArgumentException::class.java) { session.authenticate() }
        session.close()
        assertEquals(1, native.closeCount)
        assertThrows(IllegalArgumentException::class.java) {
            WindowsNetworkServiceHost.WinApi(native).openPacketPipe(owner, "\\\\.\\pipe\\OzeroNetworkDirect-not-a-uuid")
        }
    }

    private class NativeFake(
        id: UUID,
        private val pipeName: String = "\\\\.\\pipe\\OzeroNetworkPacket",
    ) : WindowsNetworkServiceNativeCalls {
        private val pipe = Pointer.createConstant(0x1010)
        private val descriptor = Pointer.createConstant(0x2020)
        private val bytes = ByteBuffer.allocate(16)
            .putLong(id.mostSignificantBits).putLong(id.leastSignificantBits).array()
        private var position = 0
        private var lastErrorCode = 0
        private var lastReadCount = 0
        private var eventNumber = 0
        var impersonated = false
        var closeCount = 0
        var disconnectCount = 0
        var readCount = 0
        var failCancelOnce = false

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "ConnectNamedPipe", "ResetEvent" -> 1
            "ReadFile" -> {
                val size = arguments[2] as Int
                (arguments[1] as Pointer).write(0, bytes, position, size)
                (arguments[3] as Pointer).setInt(0, size)
                lastReadCount = size
                position += size
                readCount++
                1
            }
            "GetOverlappedResult" -> {
                (arguments[2] as Pointer).setInt(0, lastReadCount)
                1
            }
            "GetNamedPipeClientProcessId" -> {
                (arguments[1] as Pointer).setInt(0, 124)
                1
            }
            "CancelIoEx" -> {
                lastErrorCode = if (failCancelOnce) 5 else 1168
                failCancelOnce = false
                0
            }
            "DisconnectNamedPipe" -> {
                disconnectCount++
                1
            }
            "CloseHandle" -> {
                if (arguments[0] == pipe) closeCount++
                1
            }
            else -> error("Unexpected kernel call: $name")
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int = when (name) {
            "ConvertStringSecurityDescriptorToSecurityDescriptorW" -> {
                (arguments[2] as Pointer).setPointer(0, descriptor)
                1
            }
            "ImpersonateNamedPipeClient" -> {
                impersonated = true
                1
            }
            else -> error("Unexpected security call: $name")
        }

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? = when (name) {
            "CreateNamedPipeW" -> {
                assertEquals(pipeName, arguments[0].toString())
                assertTrue((arguments[2] as Int) and 0x8 != 0)
                assertTrue((arguments[1] as Int) and 0x40000000 != 0)
                pipe
            }
            "CreateEventW" -> Pointer.createConstant((0x3030 + eventNumber++).toLong())
            "LocalFree" -> null
            else -> error("Unexpected pointer call: $name")
        }

        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer? = error("Unexpected call: $name")
        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error("Unexpected call: $name")
        override fun lastError(): Int = lastErrorCode
    }
}
