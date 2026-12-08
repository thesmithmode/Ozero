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
    fun `parameters opens the dedicated Sing-box screen instead of the server catalog`() {
        assertEquals(
            DesktopTab.Settings to SettingsDestination.Singbox,
            desktopNavigationTarget(DesktopTab.Servers, "SINGBOX"),
        )
    }
}
