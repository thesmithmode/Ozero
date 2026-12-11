package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsNetworkServiceDispatcherTest {
    @Test
    fun `dispatcher passes the broker registration and callback to SCM`() {
        val callback = Pointer(0x1234)
        var called = false

        WindowsNetworkServiceHost.dispatchService(callback) { table ->
            called = true
            val serviceName = table.getPointer(0).getWideString(0)
            assertEquals("OzeroNetworkBroker", serviceName)
            assertEquals(callback, table.getPointer(Native.POINTER_SIZE.toLong()))
            assertEquals(Pointer.NULL, table.getPointer((Native.POINTER_SIZE * 2).toLong()))
            assertEquals(Pointer.NULL, table.getPointer((Native.POINTER_SIZE * 3).toLong()))
            1 to 0
        }

        assertTrue(called)
    }

    @Test
    fun `dispatcher reports missing service and access denied SCM errors`() {
        listOf(1060, 5).forEach { errorCode ->
            val failure = assertThrows(IllegalStateException::class.java) {
                WindowsNetworkServiceHost.dispatchService(Pointer(0x1234)) { 0 to errorCode }
            }
            assertTrue(failure.message.orEmpty().contains("Win32 error $errorCode"))
        }
    }
}
