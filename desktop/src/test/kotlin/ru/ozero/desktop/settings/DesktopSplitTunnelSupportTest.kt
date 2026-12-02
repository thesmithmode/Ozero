package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopSplitTunnelSupportTest {
    @Test
    fun `desktop exposes full tunnel and functional LAN bypass`() {
        assertEquals(
            listOf("Все приложения", "Обход локальной сети"),
            DesktopSplitTunnelSupport.modes.map { it.option.title },
        )
        assertEquals(
            listOf(DesktopSplitTunnelMode.ALL, DesktopSplitTunnelMode.BYPASS_LAN),
            DesktopSplitTunnelSupport.modes.map(DesktopSplitTunnelOption::preference),
        )
    }

    @Test
    fun `desktop modes map to stable routing policy identifiers`() {
        assertEquals(listOf("all", "bypass_lan"), DesktopSplitTunnelSupport.modes.map { it.option.id })
    }
}
