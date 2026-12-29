package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class DesktopLocalizedMessageStateTest {
    @Test
    fun `warp registration reports only the known limit and never an arbitrary exception message`() {
        assertEquals("desktop_operation_warp_limit", warpRegistrationErrorKey(WarpProfileLimitException(), false))
        assertEquals(
            "desktop_operation_warp_registration_failed",
            warpRegistrationErrorKey(IllegalStateException("Достигнут лимит private-marker"), false),
        )
        assertEquals(
            "desktop_operation_warp_public_registration_failed",
            warpRegistrationErrorKey(IllegalStateException("private-marker"), true),
        )
    }

    @Test
    fun `warp limit message follows language changes`() {
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        message.setResource(warpRegistrationErrorKey(WarpProfileLimitException(), false))
        assertEquals("Достигнут лимит сохранённых WARP-профилей.", message.value)
        language = "en"
        assertEquals("The saved WARP profile limit has been reached.", message.value)
    }

    @Test
    fun `resource message follows language changes and keeps formatting arguments`() {
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        message.setResource("main_active_engine", "WARP")
        assertEquals("Активный движок: WARP", message.value)
        language = "en"
        assertEquals("Active engine: WARP", message.value)
    }

    @Test
    fun `subscription refresh counts survive a language change`() {
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        message.setResource("desktop_action_subscriptions_refresh_failed", 1, 2)
        assertEquals("Не удалось обновить подписок: 1 из 2.", message.value)
        language = "en"
        assertEquals("Could not refresh 1 of 2 subscriptions.", message.value)
    }

    @Test
    fun `plain text replaces resource message and null clears it`() {
        val message = DesktopLocalizedMessageState { "en" }
        message.setResource("main_active_engine", "WARP")
        message.value = "External error"
        assertEquals("External error", message.value)
        message.value = null
        assertNull(message.value)
    }

    @Test
    fun `runtime reason codes follow language changes`() {
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        message.value = DesktopUiText.byeDpiLinuxPrerequisite
        assertEquals(DesktopUiText.render(DesktopUiText.byeDpiLinuxPrerequisite, "ru"), message.value)
        language = "en"
        assertEquals(DesktopUiText.render(DesktopUiText.byeDpiLinuxPrerequisite, "en"), message.value)
    }
}
