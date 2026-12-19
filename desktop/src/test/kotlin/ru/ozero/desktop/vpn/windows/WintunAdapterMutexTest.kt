package ru.ozero.desktop.vpn.windows

import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class WintunAdapterMutexTest {
    private val handle = Pointer(17)
    private val library = FakeWindowsLibrary().apply {
        onPointer = { name, args ->
            assertEquals("CreateMutexW", name)
            assertEquals(0, args[1])
            assertEquals("Local\\Ozero.PolicyTun.Singbox.v1", args[2].toString())
            handle
        }
    }

    @Test
    fun `owned and abandoned mutexes always close the handle even if release throws`() {
        for (status in listOf(0, 0x80)) {
            library.calls.clear()
            library.onInt = { name, args ->
                assertSame(handle, args[0])
                when (name) {
                    "WaitForSingleObject" -> {
                        assertEquals(0, args[1])
                        status
                    }
                    "ReleaseMutex" -> throw IllegalStateException("release failed")
                    else -> 1
                }
            }
            WintunAdapterMutex.acquire(library).close()
            assertEquals(listOf("CreateMutexW", "WaitForSingleObject", "ReleaseMutex", "CloseHandle"), library.calls)
        }
    }

    @Test
    fun `contended or invalid wait result closes the handle without releasing another owner`() {
        for (status in listOf(258, -1)) {
            library.calls.clear()
            library.onInt = { name, _ -> if (name == "WaitForSingleObject") status else 1 }
            assertThrows(IllegalStateException::class.java) { WintunAdapterMutex.acquire(library) }
            assertEquals(listOf("CreateMutexW", "WaitForSingleObject", "CloseHandle"), library.calls)
        }
        library.calls.clear()
        library.onPointer = { _, _ -> null }
        assertThrows(IllegalStateException::class.java) { WintunAdapterMutex.acquire(library) }
        assertEquals(listOf("CreateMutexW"), library.calls)
    }

    @Test
    fun `failed wait closes its handle and preserves both native exceptions`() {
        val wait = UnsatisfiedLinkError("wait")
        val cleanup = IllegalStateException("close")
        library.onInt = { name, _ -> throw if (name == "WaitForSingleObject") wait else cleanup }
        val actual = assertThrows(UnsatisfiedLinkError::class.java) { WintunAdapterMutex.acquire(library) }
        assertSame(wait, actual)
        assertEquals(listOf(cleanup), actual.suppressed.toList())
        assertEquals(listOf("CreateMutexW", "WaitForSingleObject", "CloseHandle"), library.calls)
    }
}
