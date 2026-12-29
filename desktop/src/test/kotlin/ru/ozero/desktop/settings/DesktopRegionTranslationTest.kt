package ru.ozero.desktop.settings

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import org.junit.jupiter.api.Test

class DesktopRegionTranslationTest {
    @Test
    fun `region labels use selected language and missing locales use default resources`() {
        assertEquals("Через VPN", DesktopStrings.get("routing_region_vpn", "ru"))
        assertEquals("Via VPN", DesktopStrings.get("routing_region_vpn", "en"))
        assertEquals("通过 VPN", DesktopStrings.get("routing_region_vpn", "zh-CN"))
        assertNotEquals(
            DesktopStrings.get("routing_region_default_effect", "en"),
            DesktopStrings.get("routing_region_default_effect", "de"),
        )
        assertEquals("Через VPN", DesktopStrings.get("routing_region_vpn", "xx"))
        assertEquals("Выбрано имён процессов: 3", DesktopStrings.get("desktop_process_selected_count", "xx", 3))
    }
}
