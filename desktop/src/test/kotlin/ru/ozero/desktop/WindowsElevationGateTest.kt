package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsElevationGateTest {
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
