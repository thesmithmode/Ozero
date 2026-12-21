package ru.ozero.desktop

import kotlin.test.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopHomeEngineSelectionTest {
    @Test
    fun `dock follows the same engine as the home selection`() {
        fun destination(manual: String?, runtime: String?, state: State): SettingsDestination? {
            val selected = desktopHomeSelectedEngine(manual, runtime, state)
            return desktopNavigationTarget(DesktopTab.Servers, selected).second
        }

        assertEquals(SettingsDestination.AutoMode, destination(null, null, State.STOPPED))
        assertEquals(SettingsDestination.Warp, destination("WARP", null, State.STOPPED))
        assertEquals(SettingsDestination.Singbox, destination(null, "SINGBOX", State.STARTING))
        assertEquals(SettingsDestination.Singbox, destination(null, "SINGBOX", State.VERIFIED))
        assertEquals(SettingsDestination.Singbox, destination(null, "SINGBOX", State.FAILED))
        assertEquals(SettingsDestination.Warp, destination("WARP", null, State.FAILED))
        assertEquals(SettingsDestination.AutoMode, destination(null, null, State.FAILED))
        assertEquals(SettingsDestination.AutoMode, destination(null, null, State.STARTING))
        assertEquals(SettingsDestination.Singbox, destination(null, "SINGBOX", State.ACTIVE_UNVERIFIED))
        assertEquals(SettingsDestination.Singbox, destination(null, "SINGBOX", State.VERIFIED))
        assertEquals(SettingsDestination.Warp, destination("WARP", "SINGBOX", State.VERIFIED))
        assertEquals(SettingsDestination.Warp, destination("WARP", "SINGBOX", State.STARTING))
        assertEquals(SettingsDestination.Singbox, destination("WARP", "SINGBOX", State.FAILED))
        assertEquals(SettingsDestination.Warp, destination("WARP", "SINGBOX", State.STOPPING))
    }
}
