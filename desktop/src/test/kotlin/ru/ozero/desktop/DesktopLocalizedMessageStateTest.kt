package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopStrings

class DesktopLocalizedMessageStateTest {
    @Test
    fun `desktop action messages use each language resource and preserve format arguments`() {
        val qualifiers = mapOf(
            "ru" to "values", "en" to "values-en", "zh-CN" to "values-zh-rCN",
            "es" to "values-es", "ar" to "values-ar", "fr" to "values-fr",
            "hi" to "values-hi", "pt" to "values-pt", "de" to "values-de", "ja" to "values-ja",
        )
        fun resources(qualifier: String): Map<String, String> {
            val path = "ozero-android-strings/$qualifier/strings_desktop_actions.xml"
            val xml = requireNotNull(javaClass.classLoader.getResourceAsStream(path)) { path }
                .use { it.readBytes().decodeToString() }
            return DesktopStrings.parse(xml).also {
                assertEquals(Regex("<string\\s+name=").findAll(xml).count(), it.size, qualifier)
            }
        }
        val original = resources("values")
        val arguments = Regex("%[0-9]+\\\$[a-zA-Z]")
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        assertEquals(DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).toSet(), qualifiers.keys)
        qualifiers.forEach { (tag, qualifier) ->
            language = tag
            val translated = resources(qualifier)
            assertEquals(original.keys, translated.keys, tag)
            original.forEach { (key, source) ->
                val value = translated.getValue(key)
                assertTrue(value.isNotBlank(), "$tag: $key")
                assertEquals(
                    arguments.findAll(source).map { it.value }.toSet(),
                    arguments.findAll(value).map { it.value }.toSet(),
                    "$tag: $key",
                )
                message.setResource(key, 17, 29)
                assertEquals(
                    String.format(java.util.Locale.forLanguageTag(tag), value, 17, 29),
                    message.value,
                    "$tag: $key",
                )
            }
        }
    }

    @Test
    fun `dns save and saved preview errors have translations and follow language changes`() {
        val errors = mapOf(
            "desktop_action_dns_save_failed" to "Не удалось сохранить DNS-сервер.",
            "desktop_action_saved_preview_read_failed" to
                "Не удалось безопасно прочитать сохранённый локальный профиль.",
        )
        var language = "ru"
        val message = DesktopLocalizedMessageState { language }
        errors.forEach { (key, source) ->
            language = "ru"
            message.setResource(key)
            assertEquals(source, message.value)
            DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).forEach { tag ->
                language = tag
                assertEquals(DesktopStrings.getExact(key, tag), message.value, "$tag: $key")
                if (tag != "ru") assertTrue(message.value != source, "$tag: $key")
            }
        }
    }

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
