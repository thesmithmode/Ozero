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
    fun `platform specific engines require an available runtime before enabling a chip`() {
        val enabledEngineIds = desktopEnabledManualEngineChipIds(
            engineAutoPriority = listOf(
                DesktopEngineOption.WARP.name,
                DesktopEngineOption.BYEDPI.name,
                DesktopEngineOption.URNETWORK.name,
                DesktopEngineOption.TGWSS.name,
                "UNKNOWN",
                DesktopEngineOption.SINGBOX.name,
            ),
            configuredEngineIds = setOf(
                DesktopEngineOption.OPERA.name,
                DesktopEngineOption.MASQUE.name,
                DesktopEngineOption.MASTERDNS.name,
            ),
            platformSupportedEngineIds = setOf(DesktopEngineOption.URNETWORK.name),
        )

        assertEquals(
            setOf(
                DesktopEngineOption.WARP.name,
                DesktopEngineOption.URNETWORK.name,
                DesktopEngineOption.SINGBOX.name,
                DesktopEngineOption.OPERA.name,
                DesktopEngineOption.MASQUE.name,
                DesktopEngineOption.MASTERDNS.name,
            ),
            enabledEngineIds,
        )
    }

    @Test
    fun `available ByeDPI runtime enables the manual engine chip`() {
        val enabledEngineIds = desktopEnabledManualEngineChipIds(
            engineAutoPriority = listOf(DesktopEngineOption.BYEDPI.name),
            configuredEngineIds = emptySet(),
            platformSupportedEngineIds = setOf(DesktopEngineOption.BYEDPI.name),
        )

        assertEquals(setOf(DesktopEngineOption.BYEDPI.name), enabledEngineIds)
    }
}
