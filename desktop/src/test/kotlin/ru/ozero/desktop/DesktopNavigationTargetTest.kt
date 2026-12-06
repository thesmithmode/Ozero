package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopNavigationTargetTest {
    @Test
    fun `parameters opens WARP settings when WARP is selected`() {
        assertEquals(
            DesktopTab.Settings to SettingsDestination.Warp,
            desktopNavigationTarget(DesktopTab.Servers, "WARP"),
        )
    }

    @Test
    fun `parameters keeps the server screen for other engines`() {
        assertEquals(
            DesktopTab.Servers to null,
            desktopNavigationTarget(DesktopTab.Servers, "SINGBOX"),
        )
    }
}
