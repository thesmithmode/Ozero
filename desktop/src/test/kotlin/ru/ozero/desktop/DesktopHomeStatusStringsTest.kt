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
        assertNull(desktopHomeStatusKey("Проверка подключения…"))
        assertNull(desktopHomeStatusKey("Локальный режим"))
    }
}
