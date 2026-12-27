package ru.ozero.desktop

import kotlin.test.assertEquals
import kotlin.test.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class DesktopHomeEngineSelectionTest {
    @Test
    fun `switch targets require a running session and an available different engine`() {
        fun target(previous: String?, selected: String?, running: String?, active: Boolean = true) =
            homeSwitchTarget(previous, selected, running, active, listOf("WARP", "SINGBOX")) {
                it in setOf("WARP", "SINGBOX")
            }

        assertNull(target("SINGBOX", "WARP", "SINGBOX", active = false))
        assertNull(target("SINGBOX", "OPERA", "SINGBOX"))
        assertNull(target("WARP", "SINGBOX", "SINGBOX"))
        assertNull(target("SINGBOX", "SINGBOX", "WARP"))
        assertEquals("WARP", target("SINGBOX", "WARP", "SINGBOX"))
        assertEquals("WARP", target("SINGBOX", null, "SINGBOX"))
        assertNull(target("SINGBOX", null, "WARP"))
        assertEquals("WARP", target(null, "WARP", "SINGBOX"))
    }

    @Test
    fun `selecting a manual engine during auto invalidates even a matching or unavailable target`() {
        assertEquals(true, shouldReplacePendingAutoSelection(null, "WARP", true))
        assertEquals(true, shouldReplacePendingAutoSelection(null, "OPERA", true))
        assertEquals(false, shouldReplacePendingAutoSelection(null, "WARP", false))
        assertEquals(false, shouldReplacePendingAutoSelection("WARP", "OPERA", true))
        assertEquals(false, shouldReplacePendingAutoSelection(null, null, true))
    }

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
