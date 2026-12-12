package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopNavigationStateMatrixTest {
    @Test
    fun `unrecognized home shortcuts preserve both destination and the pending back route`() {
        DesktopTab.entries.forEach { source ->
            val state = DesktopAppNavigationState()
            state.openTab(source)
            state.selectDockTab(DesktopTab.Servers, null)
            listOf("", "warp", " WARP ", "missing").forEach { invalid ->
                state.openHomeEngineSettings(invalid)
                assertEquals(DesktopTab.Settings, state.selectedTabState.value)
                assertEquals(SettingsDestination.AutoMode, state.settingsDestinationState.value)
            }
            state.back()
            assertEquals(source, state.selectedTabState.value)
            assertNull(state.settingsDestinationState.value)
            state.back()
            assertEquals(DesktopTab.Home, state.selectedTabState.value)
        }
    }

    @Test
    fun `reselecting parameters replaces the prior source and shortcut resets it to home`() {
        val state = DesktopAppNavigationState()
        state.openTab(DesktopTab.SplitTunnel)
        state.selectDockTab(DesktopTab.Servers, DesktopEngineOption.WARP.name)
        state.selectDockTab(DesktopTab.Servers, "unknown")
        assertEquals(SettingsDestination.AutoMode, state.settingsDestinationState.value)
        state.back()
        assertEquals(DesktopTab.Settings, state.selectedTabState.value)
        assertNull(state.settingsDestinationState.value)
        state.openSettingsDestination(SettingsDestination.Backup)
        state.openHomeEngineSettings(DesktopEngineOption.OPERA.name)
        assertEquals(SettingsDestination.Opera, state.settingsDestinationState.value)
        state.back()
        assertEquals(DesktopTab.Home, state.selectedTabState.value)
        assertNull(state.settingsDestinationState.value)
    }

    @Test
    fun `opening every tab clears the active destination and back resolves to home`() {
        DesktopTab.entries.forEach { tab ->
            val state = DesktopAppNavigationState()
            state.openHomeDestination(SettingsDestination.Backup)

            state.openTab(tab)

            assertEquals(tab, state.selectedTabState.value, tab.name)
            assertNull(state.settingsDestinationState.value, tab.name)
            state.back()
            assertEquals(DesktopTab.Home, state.selectedTabState.value, tab.name)
            assertNull(state.settingsDestinationState.value, tab.name)
        }
    }

    @Test
    fun `server settings route restores the tab from which parameters were opened`() {
        DesktopTab.entries.forEach { source ->
            val state = DesktopAppNavigationState()
            state.openTab(source)

            state.selectDockTab(DesktopTab.Servers, DesktopEngineOption.WARP.name)

            assertEquals(DesktopTab.Settings, state.selectedTabState.value, source.name)
            assertEquals(SettingsDestination.Warp, state.settingsDestinationState.value, source.name)
            state.back()
            assertEquals(source, state.selectedTabState.value, source.name)
            assertNull(state.settingsDestinationState.value, source.name)
        }
    }

    @Test
    fun `direct dock tabs clear destinations without retaining a stale return route`() {
        val cases = listOf(
            DesktopTab.Home to DesktopTab.SplitTunnel,
            DesktopTab.Settings to DesktopTab.Home,
            DesktopTab.Servers to DesktopTab.SplitTunnel,
            DesktopTab.SplitTunnel to DesktopTab.Settings,
        )

        cases.forEach { (source, target) ->
            val state = DesktopAppNavigationState()
            state.openTab(source)
            state.openHomeDestination(SettingsDestination.About)

            state.selectDockTab(target, DesktopEngineOption.OPERA.name)

            assertEquals(target, state.selectedTabState.value)
            assertNull(state.settingsDestinationState.value)
            state.back()
            assertEquals(DesktopTab.Home, state.selectedTabState.value)
        }
    }

    @Test
    fun `opening a nested settings page resets the back target to the settings tab`() {
        val state = DesktopAppNavigationState()
        state.openHomeDestination(SettingsDestination.Backup)

        state.openSettingsDestination(SettingsDestination.About)
        state.back()

        assertEquals(DesktopTab.Settings, state.selectedTabState.value)
        assertNull(state.settingsDestinationState.value)
    }

    @Test
    fun `engine log labels cover every engine and unknown identifiers`() {
        DesktopEngineOption.entries.forEach { engine ->
            assertEquals(engine.displayName, desktopEngineLogLabel(engine.name), engine.name)
        }
        listOf(null, "", "unknown", "warp").forEach { engineId ->
            assertEquals("Auto", desktopEngineLogLabel(engineId), engineId)
        }
    }

    @Test
    fun `non server dock targets map directly to their own tabs`() {
        DesktopTab.entries.filterNot { it == DesktopTab.Servers }.forEach { tab ->
            assertEquals(tab to null, desktopNavigationTarget(tab, DesktopEngineOption.FPTN.name), tab.name)
        }
    }
}
