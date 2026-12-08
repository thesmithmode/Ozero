package ru.ozero.desktop

import com.sun.jna.Function
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries

class WindowsElevationGateTest {
    @Test
    @EnabledOnOs(OS.WINDOWS)
    fun `checking Windows elevation leaves the shared kernel library callable`() {
        val kernel = WindowsSystemLibraries.kernel32

        WindowsElevationGate.currentStatus()

        assertEquals(
            ProcessHandle.current().pid(),
            kernel.getFunction("GetCurrentProcessId", Function.ALT_CONVENTION).invokeInt(emptyArray()).toLong(),
        )
    }

    @Test
    fun `elevated Windows process is blocked before Compose startup`() {
        assertTrue(WindowsElevationGate.shouldBlock(true, WindowsElevationStatus.ELEVATED))
    }

    @Test
    fun `unknown Windows token status is blocked closed`() {
        assertTrue(WindowsElevationGate.shouldBlock(true, WindowsElevationStatus.UNKNOWN))
    }

    @Test
    fun `unelevated Windows process is allowed`() {
        assertFalse(WindowsElevationGate.shouldBlock(true, WindowsElevationStatus.UNELEVATED))
    }

    @Test
    fun `non-Windows process is not subject to Windows token gate`() {
        assertFalse(WindowsElevationGate.shouldBlock(false, WindowsElevationStatus.ELEVATED))
    }

    @Test
    fun `elevated startup reports the block without invoking Compose`() {
        val events = mutableListOf<String>()

        launchDesktopUi(
            isWindows = true,
            status = WindowsElevationStatus.ELEVATED,
            showBlockedMessage = { events += "blocked" },
            launch = { events += "compose" },
        )

        assertEquals(listOf("blocked"), events)
    }

    @Test
    fun `unelevated startup enters Compose without showing a warning`() {
        val events = mutableListOf<String>()

        launchDesktopUi(
            isWindows = true,
            status = WindowsElevationStatus.UNELEVATED,
            showBlockedMessage = { events += "blocked" },
            launch = { events += "compose" },
        )

        assertEquals(listOf("compose"), events)
    }
}
