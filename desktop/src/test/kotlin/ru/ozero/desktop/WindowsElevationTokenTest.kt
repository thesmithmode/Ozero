package ru.ozero.desktop

import com.sun.jna.Memory
import com.sun.jna.Pointer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.windows.FakeWindowsLibrary

class WindowsElevationTokenTest {
    private val token = Pointer(37)
    private val process = Pointer(-1)
    private val kernel = FakeWindowsLibrary().apply {
        onPointer = { _, _ -> process }
        onInt = { _, _ -> 1 }
    }
    private val security = FakeWindowsLibrary()

    @Test
    fun `missing native libraries and missing token handles leave Windows UI blocked`() {
        val missing = WindowsElevationGate.windowsStatus({ kernel }, { throw UnsatisfiedLinkError() })
        assertEquals(WindowsElevationStatus.UNKNOWN, missing)
        assertTrue(kernel.calls.isEmpty())

        for (opened in listOf(0, 1)) {
            security.onInt = { _, _ -> opened }
            assertEquals(WindowsElevationStatus.UNKNOWN, status())
        }
        assertEquals(List(2) { "GetCurrentProcess" }, kernel.calls)
        assertEquals(List(2) { "OpenProcessToken" }, security.calls)
    }

    @Test
    fun `only a complete successful token query can authorize startup and the owned handle always closes`() {
        for ((result, length, value) in listOf(
            Triple(1, 4, 0),
            Triple(1, 4, 1),
            Triple(1, 4, -1),
            Triple(0, 4, 0),
            Triple(1, 3, 0),
            Triple(-1, 0, 0),
        )) {
            val observed = mutableListOf<Any?>()
            security.calls.clear()
            kernel.calls.clear()
            security.onInt = { name, args ->
                when (name) {
                    "OpenProcessToken" -> {
                        observed.addAll(args.take(2))
                        (args[2] as Memory).setPointer(0, token)
                        1
                    }
                    "GetTokenInformation" -> {
                        observed.addAll(args.take(2))
                        observed += args[3]
                        if (result == -1) error("query failed")
                        (args[2] as Memory).setInt(0, value)
                        (args[4] as Memory).setInt(0, length)
                        result
                    }
                    else -> error("Unexpected API")
                }
            }
            kernel.onInt = { _, args ->
                observed += args.single()
                1
            }

            val actual = status()

            val expected = when {
                result != 1 || length < 4 -> WindowsElevationStatus.UNKNOWN
                value == 0 -> WindowsElevationStatus.UNELEVATED
                else -> WindowsElevationStatus.ELEVATED
            }
            assertEquals(expected, actual)
            assertEquals(expected != WindowsElevationStatus.UNELEVATED, WindowsElevationGate.shouldBlock(true, actual))
            assertEquals(listOf(process, 8, token, 20, 4, token), observed)
            assertEquals(listOf("GetCurrentProcess", "CloseHandle"), kernel.calls)
            assertEquals(listOf("OpenProcessToken", "GetTokenInformation"), security.calls)
        }
    }

    private fun status() = WindowsElevationGate.windowsStatus({ kernel }, { security })
}
