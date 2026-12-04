package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSplitTunnelSupportTest {
    @Test
    fun `desktop exposes full tunnel and functional LAN bypass`() {
        assertEquals(
            listOf(
                "Все приложения",
                "Обход локальной сети",
                "Только выбранные приложения",
                "Все, кроме выбранных приложений",
            ),
            DesktopSplitTunnelSupport.modes.map(DesktopSplitTunnelOption::title),
        )
        assertTrue(DesktopSplitTunnelOption.AllApps.available)
        assertTrue(DesktopSplitTunnelOption.BypassLan.available)
        assertFalse(DesktopSplitTunnelOption.Allowlist.available)
        assertFalse(DesktopSplitTunnelOption.Blocklist.available)
    }

    @Test
    fun `per app routing blocker names required process scoped backend support`() {
        assertTrue(DesktopSplitTunnelSupport.apiBlocker.contains("Linux"))
        assertTrue(DesktopSplitTunnelSupport.apiBlocker.contains("Windows Filtering Platform"))
    }

    @Test
    fun `desktop home summary names the current LAN routing policy without claiming per app modes`() {
        assertEquals(
            "Обход локальной сети выключен для движков с системной маршрутизацией.",
            desktopSplitTunnelModeSummary(DesktopSplitTunnelMode.ALL),
        )
        assertEquals(
            "Обход локальной сети включён для движков с системной маршрутизацией.",
            desktopSplitTunnelModeSummary(DesktopSplitTunnelMode.BYPASS_LAN),
        )
    }
}
