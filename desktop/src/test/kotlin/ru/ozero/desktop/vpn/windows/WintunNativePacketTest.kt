package ru.ozero.desktop.vpn.windows

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Function
import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WintunNativePacketTest {
    private fun interface Receive : Callback {
        fun invoke(session: Pointer, size: Pointer): Pointer?
    }
    private fun interface Consume : Callback {
        fun invoke(session: Pointer, packet: Pointer)
    }
    private fun interface Allocate : Callback {
        fun invoke(session: Pointer, size: Int): Pointer?
    }
    private fun interface Event : Callback {
        fun invoke(session: Pointer): Pointer?
    }
    private fun interface Wait : Callback {
        fun invoke(event: Pointer, timeout: Int): Int
    }
    private fun interface LastError : Callback {
        fun invoke(): Int
    }
    private fun interface GetLuid : Callback {
        fun invoke(adapter: Pointer, luid: Pointer)
    }

    private class Driver : AutoCloseable {
        val session: Pointer = Pointer.createConstant(42)
        val packet = Memory(64)
        var size = 4
        var error = 5
        var wait = 0
        var available = true
        var releases = 0
        var sent = byteArrayOf()
        var allocated = 0
        var timeout = -1
        var closed = false
        var indexResult = 0
        var interfaceIndex = 123
        private val callbacks = mapOf<String, Callback>(
            "WintunReceivePacket" to Receive { _, out ->
                out.setInt(0, size)
                if (available) packet else null
            },
            "WintunReleaseReceivePacket" to Consume { _, _ -> releases++ },
            "WintunAllocateSendPacket" to Allocate { _, count ->
                allocated = count
                if (available) packet else null
            },
            "WintunSendPacket" to Consume { _, data -> sent = data.getByteArray(0, allocated) },
            "WintunGetReadWaitEvent" to Event { if (available) session else null },
            "WaitForSingleObject" to Wait { _, millis ->
                timeout = millis
                wait
            },
            "GetLastError" to LastError { error },
            "WintunGetAdapterLUID" to GetLuid { _, luid -> luid.setLong(0, 0x12345678L) },
        )

        private fun resolve(name: String): Function {
            val callback = callbacks[name] ?: callbacks.getValue("GetLastError")
            return Function.getFunction(CallbackReference.getFunctionPointer(callback))
        }

        val api = JnaWintunApi(
            ::resolve,
            ::resolve,
            convertLuidToIndex = { luid, index ->
                assertEquals(0x12345678L, luid.getLong(0))
                index.setInt(0, interfaceIndex)
                indexResult
            },
            nativeLastError = { error },
        ) { closed = true }

        override fun close() {
            api.close()
            packet.close()
        }
    }

    @Test
    fun `interface index is resolved from the owned adapter LUID and rejects invalid conversion`() {
        Driver().use {
            assertEquals(123, it.api.interfaceIndex(it.session))
            it.indexResult = 87
            assertThrows(WintunException::class.java) { it.api.interfaceIndex(it.session) }
            it.indexResult = 0
            it.interfaceIndex = 0
            assertThrows(WintunException::class.java) { it.api.interfaceIndex(it.session) }
        }
    }

    @Test
    fun `native packet is copied before release and invalid unsigned lengths are released too`() {
        val driver = Driver()
        driver.use {
            val payload = byteArrayOf(1, 2, 3, 4)
            it.packet.write(0, payload, 0, payload.size)
            val actual = it.api.receive(it.session)
            it.packet.clear()
            assertArrayEquals(payload, actual)
            assertEquals(1, it.releases)
            for (bad in listOf(0, -1, WintunConfig.MAX_IP_PACKET_SIZE + 1)) {
                it.size = bad
                assertThrows(WintunException::class.java) { it.api.receive(it.session) }
            }
            assertEquals(4, it.releases)
        }
        assertTrue(driver.closed)
    }

    @Test
    fun `empty queue is distinct from a native error and neither releases a packet`() {
        Driver().use {
            it.available = false
            it.error = 259
            assertNull(it.api.receive(it.session))
            it.error = 5
            val failure = assertThrows(WintunException::class.java) { it.api.receive(it.session) }
            assertEquals(5, failure.windowsError)
            assertEquals(0, it.releases)
            assertTrue(it.api.failure("open").message.orEmpty().contains("installed Windows VPN service"))
            it.error = 87
            assertFalse(it.api.failure("open").message.orEmpty().contains("installed Windows VPN service"))
        }
    }

    @Test
    fun `send copies exactly the allocated bytes and propagates allocation errors`() {
        Driver().use {
            val payload = byteArrayOf(0, 1, -1, 2)
            it.api.send(it.session, payload)
            assertEquals(payload.size, it.allocated)
            assertArrayEquals(payload, it.sent)
            it.available = false
            val failure = assertThrows(WintunException::class.java) { it.api.send(it.session, byteArrayOf(7)) }
            assertEquals(5, failure.windowsError)
            assertArrayEquals(payload, it.sent)
        }
    }

    @Test
    fun `wait distinguishes signaled timeout failed and missing event handles`() {
        Driver().use {
            assertTrue(it.api.awaitPacket(it.session, 77))
            assertEquals(77, it.timeout)
            it.wait = 258
            assertFalse(it.api.awaitPacket(it.session, 13))
            it.wait = -1
            val failure = assertThrows(WintunException::class.java) { it.api.awaitPacket(it.session, 21) }
            assertEquals(5, failure.windowsError)
            it.available = false
            assertThrows(WintunException::class.java) { it.api.awaitPacket(it.session, 99) }
            assertEquals(21, it.timeout)
        }
    }
}
