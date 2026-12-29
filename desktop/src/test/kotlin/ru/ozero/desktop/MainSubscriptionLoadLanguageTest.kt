package ru.ozero.desktop

import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopSubscriptionStore

internal class MainSubscriptionLoadLanguageTest : MainDesktopActionFixture() {
    @Test
    fun `initial catalog error follows the selected language`() {
        val file = DesktopSubscriptionStore.defaultDesktopSubscriptionFile()
        Files.createDirectories(file.parent)
        Files.writeString(file, "{malformed")
        with(desktop) {
            userPreferences = userPreferences.copy(languageTag = "ru")
            assertEquals("Не удалось загрузить подписки sing-box.", subscriptionError)
            userPreferences = userPreferences.copy(languageTag = "en")
            assertEquals("Could not load sing-box subscriptions.", subscriptionError)
        }
        assertEquals("{malformed", Files.readString(file))
    }
}
