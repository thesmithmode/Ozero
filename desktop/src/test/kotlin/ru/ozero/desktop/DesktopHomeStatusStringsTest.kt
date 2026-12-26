package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

class DesktopHomeStatusStringsTest {
    @Test
    fun `exit node strings use the Android translations`() {
        val strings = mapOf(
            "ip_card_loading" to ("Определяем IP…" to "Resolving IP…"),
            "ip_card_refresh" to ("Обновить" to "Refresh"),
            "ip_card_country_unknown" to ("Страна неизвестна" to "Unknown country"),
        )
        strings.forEach { (key, values) ->
            assertEquals(values.first, DesktopStrings.get(key, "ru"))
            assertEquals(values.second, DesktopStrings.get(key, "en"))
        }
        assertEquals(
            "Не удалось получить IP: detail",
            DesktopStrings.get("ip_card_error", "ru", "detail"),
        )
        assertEquals("Failed to fetch IP: detail", DesktopStrings.get("ip_card_error", "en", "detail"))
    }

    @Test
    fun `home statuses map to the Android main_status resources with the same Russian text`() {
        listOf("Отключено", "Подключение…", "Подключено", "Отключение…", "Ошибка").forEach { status ->
            val key = requireNotNull(desktopHomeStatusKey(status)) { status }
            assertEquals(status, DesktopStrings.get(key, "ru"))
            assertEquals(true, DesktopStrings.get(key, "en") != status, key)
        }
        assertNull(desktopHomeStatusKey("Unexpected status"))
    }

    @Test
    fun onlyAnOwnedVerifiedTunCanShowSingboxAsConnected() {
        assertNull(singboxTunStatusKey(null, DesktopHomeAccess.Confirmed))
        assertNull(singboxTunStatusKey("warp", DesktopHomeAccess.Confirmed))
        assertNull(singboxTunStatusKey("singbox", DesktopHomeAccess.Standard))
        assertEquals("desktop_status_checking", singboxTunStatusKey("singbox", DesktopHomeAccess.Checking))
        assertEquals("desktop_status_unconfirmed", singboxTunStatusKey("singbox", DesktopHomeAccess.Unconfirmed))
        assertEquals("main_status_connected", singboxTunStatusKey("singbox", DesktopHomeAccess.Confirmed))
        assertEquals("main_status_connected", singboxTunStatusKey("byedpi-singbox", DesktopHomeAccess.Confirmed))
        assertEquals("main_status_failed", singboxTunStatusKey("singbox", DesktopHomeAccess.Failed))
    }

    @Test
    fun `checking local and unverified routes never masquerade as verified in any UI language`() {
        val statuses = mapOf(
            "Проверка подключения…" to "Checking connection…",
            "Локальный режим" to "Local mode",
            "Доступ в интернет не подтверждён" to "Internet access unverified",
        )
        val keys = statuses.map { (russian, english) ->
            val key = requireNotNull(desktopHomeStatusKey(russian)) { russian }
            assertEquals(russian, DesktopStrings.get(key, "ru"))
            assertEquals(english, DesktopStrings.get(key, "en"))
            key
        }
        DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
            val translated = keys.map { DesktopStrings.get(it, tag) }
            assertEquals(keys.size, translated.distinct().size, tag)
            assertEquals(false, DesktopStrings.get("main_status_connected", tag) in translated, tag)
        }
    }
}
