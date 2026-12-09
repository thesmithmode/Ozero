package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopEngineOption

class DesktopNetworkSettingsTest {
    @Test
    fun `IPv6 preference is available for Auto and manual engines with IPv6 routing`() {
        assertTrue(desktopIpv6Available(null))
        listOf(
            DesktopEngineOption.BYEDPI,
            DesktopEngineOption.FPTN,
            DesktopEngineOption.MASQUE,
            DesktopEngineOption.SINGBOX,
            DesktopEngineOption.URNETWORK,
            DesktopEngineOption.WARP,
        ).forEach { engine -> assertTrue(desktopIpv6Available(engine.name)) }
    }

    @Test
    fun `IPv6 preference is unavailable for engines without IPv6 routing`() {
        listOf(
            DesktopEngineOption.MASTERDNS,
            DesktopEngineOption.OPERA,
            DesktopEngineOption.TGWSS,
            DesktopEngineOption.GFVPN,
        ).forEach { engine -> assertFalse(desktopIpv6Available(engine.name)) }
        assertFalse(desktopIpv6Available("UNKNOWN"))
    }

    @Test
    fun `proxy connection IPv6 option follows engine capability without changing saved preference`() {
        val savedPreference = true

        assertTrue(desktopIpv6EnabledForEngine(savedPreference, "MASQUE"))
        assertFalse(desktopIpv6EnabledForEngine(savedPreference, "OPERA"))
        assertFalse(desktopIpv6EnabledForEngine(savedPreference, "masterdns"))
        assertFalse(desktopIpv6EnabledForEngine(preferenceEnabled = false, engineId = "MASQUE"))
        assertTrue(savedPreference)
    }

    @Test
    fun `IPv6 summary explains profile capability and unavailable engine behavior`() {
        val availableSummary = desktopIpv6Summary(available = true)
        val unavailableSummary = desktopIpv6Summary(available = false)

        assertTrue(availableSummary.contains("движок и его профиль поддерживают IPv6"))
        assertTrue(availableSummary.contains("не добавляет поддержку IPv6"))
        assertTrue(unavailableSummary.contains("не маршрутизирует IPv6 через VPN"))
        assertTrue(unavailableSummary.contains("Переключатель сохраняет настройку только"))
        assertTrue(unavailableSummary.contains("с поддержкой IPv6"))
        assertFalse(unavailableSummary.contains("IPv6 трафик маршрутизируется через VPN"))
        assertEquals(availableSummary, desktopIpv6Summary(available = true))
    }
}
