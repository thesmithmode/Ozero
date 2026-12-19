package ru.ozero.desktop.vpn.windows.service

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsWarpUapiPipeTest {
    private class Calls : WindowsNetworkServiceNativeCalls {
        var handle: Pointer? = Pointer.createConstant(42)
        var fail = ""
        var written = 7
        var available = 3
        val history = mutableListOf<String>()

        override fun kernelPointer(name: String, arguments: Array<out Any?>): Pointer? {
            assertEquals("CreateFileW", name)
            val expected = "\\\\.\\pipe\\ProtectedPrefix\\Administrators\\AmneziaWG\\ozero123456789"
            assertEquals(expected, arguments[0].toString())
            assertEquals(3, arguments[4])
            assertEquals(0x00100000, arguments[5])
            return handle
        }

        override fun kernelInt(name: String, arguments: Array<out Any?>): Int {
            assertEquals(handle, arguments.first())
            history += name
            if (fail == name) return 0
            when (name) {
                "GetNamedPipeServerProcessId" -> (arguments[1] as Pointer).setInt(0, 77)
                "SetNamedPipeHandleState" -> assertEquals(1, (arguments[1] as Pointer).getInt(0))
                "WriteFile" -> {
                    assertEquals(7, arguments[2])
                    assertEquals("get=1\n\n", String((arguments[1] as Pointer).getByteArray(0, 7)))
                    (arguments[3] as Pointer).setInt(0, written)
                }
                "PeekNamedPipe" -> (arguments[4] as Pointer).setInt(0, available)
                "ReadFile" -> {
                    assertEquals(available, arguments[2])
                    (arguments[1] as Pointer).write(0, byteArrayOf(1, 2, 3), 0, available)
                    (arguments[3] as Pointer).setInt(0, available)
                }
                "CloseHandle" -> Unit
                else -> error(name)
            }
            return 1
        }

        override fun advapiInt(name: String, arguments: Array<out Any?>): Int = error(name)
        override fun advapiPointer(name: String, arguments: Array<out Any?>): Pointer = error(name)
        override fun wtsInt(name: String, arguments: Array<out Any?>): Int = error(name)
        override fun lastError(): Int = error("unexpected error lookup")
    }

    private fun open(calls: Calls, trusted: Boolean = true) =
        WindowsWarpUapiPipe.open("ozero123456789", calls) { tunnel, pid ->
            assertEquals("ozero123456789", tunnel)
            assertEquals(77, pid)
            trusted
        }

    @Test
    fun `null and invalid handles are never used`() {
        val calls = Calls()
        for (invalid in listOf(null, Pointer.createConstant(-1L))) {
            calls.handle = invalid
            assertNull(open(calls))
            assertTrue(calls.history.isEmpty())
        }
    }

    @Test
    fun `untrusted server cannot receive a request`() {
        val calls = Calls()
        requireNotNull(open(calls, false)).use { assertFalse(it.request()) }
        assertEquals(listOf("GetNamedPipeServerProcessId", "CloseHandle"), calls.history)
    }

    @Test
    fun `native failures abort immediately and partial writes fail`() {
        val stages = listOf("GetNamedPipeServerProcessId", "SetNamedPipeHandleState", "WriteFile")
        stages.forEachIndexed { index, stage ->
            val calls = Calls().apply { fail = stage }
            requireNotNull(open(calls)).use { assertFalse(it.request()) }
            assertEquals(stages.take(index + 1) + "CloseHandle", calls.history)
        }
        val calls = Calls().apply { written = 6 }
        requireNotNull(open(calls)).use { assertFalse(it.request()) }
    }

    @Test
    fun `reads reject errors and oversized replies while preserving offsets`() {
        val calls = Calls()
        requireNotNull(open(calls)).use { pipe ->
            assertTrue(pipe.request())
            Memory(5).use { buffer ->
                buffer.clear()
                for (size in listOf(-1, 0, 4)) {
                    calls.available = size
                    assertEquals(if (size == 0) 0 else -1, pipe.read(buffer, 2, 3))
                }
                assertFalse("ReadFile" in calls.history)
                calls.available = 3
                for (stage in listOf("PeekNamedPipe", "ReadFile")) {
                    calls.fail = stage
                    assertEquals(-1, pipe.read(buffer, 2, 3))
                }
                calls.fail = ""
                assertEquals(3, pipe.read(buffer, 2, 3))
                assertEquals(listOf(0, 0, 1, 2, 3), buffer.getByteArray(0, 5).map(Byte::toInt))
            }
        }
        assertEquals("CloseHandle", calls.history.last())
    }
}
