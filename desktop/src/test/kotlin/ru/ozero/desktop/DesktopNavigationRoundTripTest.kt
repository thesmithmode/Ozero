package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopNavigationRoundTripTest {
    @Test
    fun `every engine shortcut returns to its originating screen and clears the destination`() {
        DesktopTab.entries.forEach { source ->
            DesktopEngineOption.entries.forEach { engine ->
                val state = DesktopAppNavigationState()
                state.openTab(source)
                state.selectDockTab(DesktopTab.Servers, engine.name)

                assertEquals(DesktopTab.Settings, state.selectedTabState.value, "$source / $engine")
                val expected = desktopHomeEngineSettingsDestination(engine.name) ?: SettingsDestination.AutoMode
                assertEquals(expected, state.settingsDestinationState.value)
                state.back()

                assertEquals(source, state.selectedTabState.value, "$source / $engine")
                assertNull(state.settingsDestinationState.value)
                state.back()
                assertEquals(DesktopTab.Home, state.selectedTabState.value)
            }
        }
    }

    @Test
    fun `switching tabs from a home shortcut does not revive its destination on back`() {
        SettingsDestination.entries.forEach { destination ->
            val state = DesktopAppNavigationState()
            state.openHomeDestination(destination)
            state.selectDockTab(DesktopTab.SplitTunnel, null)
            assertEquals(DesktopTab.SplitTunnel, state.selectedTabState.value)
            assertNull(state.settingsDestinationState.value)
            state.back()
            assertEquals(DesktopTab.Home, state.selectedTabState.value)
            assertNull(state.settingsDestinationState.value)
        }
    }
}
