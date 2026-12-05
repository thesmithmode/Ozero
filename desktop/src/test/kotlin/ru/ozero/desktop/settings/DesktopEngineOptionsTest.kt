package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopEngineOptionsTest {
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
