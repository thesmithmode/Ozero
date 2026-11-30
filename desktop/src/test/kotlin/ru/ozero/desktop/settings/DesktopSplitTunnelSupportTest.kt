package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopSplitTunnelSupportTest {
    @Test
    fun `desktop exposes full tunnel and marks unsupported Android routing modes unavailable`() {
        assertEquals(
            listOf(
                "Все приложения",
                "Обход локальной сети",
                "Только выбранные приложения",
                "Все, кроме выбранных приложений",
            ),
            DesktopSplitTunnelSupport.modes.map(DesktopSplitTunnelMode::title),
        )
        assertTrue(DesktopSplitTunnelMode.AllApps.available)
        assertFalse(DesktopSplitTunnelMode.BypassLan.available)
        assertFalse(DesktopSplitTunnelMode.Allowlist.available)
        assertFalse(DesktopSplitTunnelMode.Blocklist.available)
    }

    @Test
    fun `per app routing blocker names required process scoped backend support`() {
        assertTrue(DesktopSplitTunnelSupport.apiBlocker.contains("идентификаторам процессов"))
        assertTrue(DesktopSplitTunnelSupport.apiBlocker.contains("каждом desktop tunnel backend"))
    }
}
