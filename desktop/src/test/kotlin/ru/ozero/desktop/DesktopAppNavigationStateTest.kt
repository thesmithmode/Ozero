package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopAppNavigationStateTest {
    @Test
    fun `selected engine settings return to the home tab`() {
        val state = DesktopAppNavigationState()

        state.selectDockTab(DesktopTab.Servers, "WARP")
        assertEquals(DesktopTab.Settings, state.selectedTabState.value)
        assertEquals(SettingsDestination.Warp, state.settingsDestinationState.value)

        state.back()
        assertEquals(DesktopTab.Home, state.selectedTabState.value)
        assertNull(state.settingsDestinationState.value)
    }

    @Test
    fun `nested settings destinations return to the settings page`() {
        val state = DesktopAppNavigationState()
        state.selectDockTab(DesktopTab.Settings, null)
        state.openSettingsDestination(SettingsDestination.About)

        state.back()
        assertEquals(DesktopTab.Settings, state.selectedTabState.value)
        assertNull(state.settingsDestinationState.value)
    }
}
