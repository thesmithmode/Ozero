package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopConnectEngineSelectorTest {
    @Test
    fun `manual engine selection wins over Auto priority`() {
        val selected = selectDesktopConnectEngine("FPTN", listOf("WARP", "SINGBOX")) { true }

        assertEquals("FPTN", selected)
    }

    @Test
    fun `Auto selects first configured engine in saved priority`() {
        val selected = selectDesktopConnectEngine(null, listOf("WARP", "FPTN", "SINGBOX")) {
            it == "FPTN" || it == "SINGBOX"
        }

        assertEquals("FPTN", selected)
    }
}
