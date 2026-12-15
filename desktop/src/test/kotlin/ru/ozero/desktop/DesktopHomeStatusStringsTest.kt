package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

class DesktopHomeStatusStringsTest {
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
