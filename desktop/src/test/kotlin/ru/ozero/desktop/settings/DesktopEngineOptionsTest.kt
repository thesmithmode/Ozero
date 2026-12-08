package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId

class DesktopEngineOptionsTest {
    @Test
    fun `desktop options use shared engine identities and labels`() {
        DesktopEngineOption.entries.forEach { option ->
            val engineId = EngineId.valueOf(option.name)

            assertEquals(engineId, option.engineId)
            assertEquals(engineId.displayName, option.displayName)
        }
    }

    @Test
    fun `desktop default priority follows Android order for desktop engines`() {
        assertEquals(
            listOf(
                DesktopEngineOption.WARP.name,
                DesktopEngineOption.URNETWORK.name,
                DesktopEngineOption.BYEDPI.name,
                DesktopEngineOption.MASTERDNS.name,
                DesktopEngineOption.SINGBOX.name,
                DesktopEngineOption.FPTN.name,
                DesktopEngineOption.MASQUE.name,
            ),
            DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY,
        )
        assertFalse(DesktopEngineOption.GFVPN.name in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
        assertFalse(DesktopEngineOption.TGWSS.name in DEFAULT_DESKTOP_ENGINE_AUTO_PRIORITY)
    }

    @Test
    fun `manual chip order follows Auto priority then includes every remaining engine once`() {
        val prioritized = listOf(DesktopEngineOption.WARP, DesktopEngineOption.FPTN)

        val ordered = desktopManualEngineChipOrder(
            listOf("WARP", "UNKNOWN", "FPTN", "WARP"),
        )

        assertEquals(prioritized + DesktopEngineOption.entries.filterNot(prioritized::contains), ordered)
    }

    @Test
    fun `no Auto priority still shows the manual engine catalog`() {
        val ordered = desktopManualEngineChipOrder(emptyList())

        assertEquals(DesktopEngineOption.entries, ordered)
    }
}
