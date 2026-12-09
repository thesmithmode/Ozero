package ru.ozero.desktop.settings

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test

class DesktopEngineOptionsTest {
    @Test
    fun `desktop engine catalog preserves persisted ids display names and order`() {
        assertEquals(
            listOf(
                "BYEDPI", "URNETWORK", "WARP", "MASTERDNS", "SINGBOX",
                "FPTN", "OPERA", "TGWSS", "MASQUE", "GFVPN",
            ),
            DesktopEngineOption.entries.map { it.name },
        )
        assertEquals(
            listOf(
                "ByeDPI", "URnetwork", "WARP", "MasterDNS", "Sing-box",
                "FPTN", "Opera Proxy", "Telegram WSS", "WARP 2 (MASQUE)", "gfVPN",
            ),
            DesktopEngineOption.entries.map { it.displayName },
        )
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
