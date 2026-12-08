package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopEngineNavigationTest {
    @Test
    fun `parameters opens settings for every manual engine and Auto`() {
        val expected = mapOf(
            DesktopEngineOption.BYEDPI to SettingsDestination.ByeDpi,
            DesktopEngineOption.URNETWORK to SettingsDestination.Urnetwork,
            DesktopEngineOption.WARP to SettingsDestination.Warp,
            DesktopEngineOption.MASTERDNS to SettingsDestination.MasterDns,
            DesktopEngineOption.SINGBOX to SettingsDestination.Singbox,
            DesktopEngineOption.FPTN to SettingsDestination.Fptn,
            DesktopEngineOption.OPERA to SettingsDestination.Opera,
            DesktopEngineOption.TGWSS to SettingsDestination.TelegramWss,
            DesktopEngineOption.MASQUE to SettingsDestination.Masque,
            DesktopEngineOption.GFVPN to SettingsDestination.GfVpn,
            null to SettingsDestination.AutoMode,
        )

        assertEquals(DesktopEngineOption.entries.size + 1, expected.size)
        for ((engine, destination) in expected) {
            assertEquals(DesktopTab.Settings to destination, desktopNavigationTarget(DesktopTab.Servers, engine?.name))
        }
        assertEquals(DesktopTab.Settings to null, desktopNavigationTarget(DesktopTab.Settings, "WARP"))
    }

    @Test
    fun `manual ByeDPI logs are tagged with the engine rather than Auto`() {
        assertEquals("ByeDPI", desktopEngineLogLabel(DesktopEngineOption.BYEDPI.name))
        assertEquals("Auto", desktopEngineLogLabel(null))
    }
}
