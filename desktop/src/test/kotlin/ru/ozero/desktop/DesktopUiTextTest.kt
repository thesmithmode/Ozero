package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.settings.DesktopStrings

class DesktopUiTextTest {
    @Test
    fun `fixed connection fallbacks survive while arbitrary details remain private`() {
        val fallback = "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа к TUN."
        assertEquals(fallback, DesktopConnectionDiagnostics.sanitizeMessage(null, fallback))
        assertFalse(DesktopConnectionDiagnostics.sanitizeMessage(null, "$fallback secret").contains("secret"))
        assertFalse(DesktopConnectionDiagnostics.sanitizeMessage("private secret", fallback).contains("secret"))
    }

    @Test
    fun `known runtime architecture failures remain safe only as exact messages`() {
        val message = "The bundled sing-box runtime is available on x64 only."
        org.junit.jupiter.api.Assertions.assertTrue(DesktopStartupNotice.known(message))
        assertFalse(DesktopStartupNotice.known("$message private secret"))
        assertEquals(message, IllegalStateException(message).publicStartupReason("fallback"))
    }

    @Test
    fun `safe connection diagnostics follow language changes and preserve only numeric exit status`() {
        var language = "ru"
        val raw = "sing-box config rejected (exit -17)."
        val safe = DesktopConnectionDiagnostics.sanitizeMessage(raw, "fallback")
        val state = DesktopLocalizedMessageState { language }
        state.value = safe
        val russian = state.value
        val languages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        val translated = languages.map { tag ->
            language = tag
            requireNotNull(state.value).also {
                assertFalse(it.contains("[desktop:"), tag)
                assertFalse(it.contains(raw), tag)
                org.junit.jupiter.api.Assertions.assertTrue(it.contains("-17"), tag)
            }
        }
        assertEquals(languages.size, translated.distinct().size)
        language = "ru"
        assertEquals(russian, state.value)
        val malformed = DesktopConnectionDiagnostics.sanitizeMessage("$raw private token", "fallback")
        assertFalse(DesktopUiText.render(malformed, "en").contains("private token"))
        assertEquals(
            "ERROR sing-box rejected the configuration (exit code: -17). Check the profile and log.",
            DesktopUiText.render("ERROR $safe", "en"),
        )
    }

    @Test
    fun `static diagnostics are localized in every supported language`() {
        val messages = listOf(
            "Подключение отменено.",
            "Обнаружен конфликт сетевых маршрутов. Отключите другой VPN и повторите подключение.",
            "Не удалось запустить MASQUE. Подробности и причина ошибки доступны в журнале.",
            "Не удалось запустить ByeDPI. Проверьте журнал и убедитесь, что системные зависимости доступны.",
            "sing-box неожиданно завершил работу. Защищённые маршруты сохраняются до отключения.",
            "Не удалось запустить sing-box. Подробности и причина ошибки доступны в журнале.",
            "Не удалось запустить FPTN. Подробности доступны в журнале.",
            "Не удалось запустить Opera. Подробности доступны в журнале.",
            "Необходимый системный компонент недоступен. Установите его и повторите попытку.",
            "Время ожидания подключения истекло. Проверьте интернет-соединение и повторите попытку.",
            "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале.",
            "Истекло время проверки конфигурации sing-box. Проверьте профиль и повторите попытку.",
            "sing-box не запустился за отведённое время. Подробности доступны в журнале.",
        )
        val languages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        messages.forEach { message ->
            assertEquals(message, DesktopUiText.render(message, "ru"))
            assertEquals(languages.size, languages.map { DesktopUiText.render(message, it) }.distinct().size, message)
        }
    }

    private val reasons = listOf(
        DesktopUiText.byeDpiLinuxPrerequisite,
        DesktopUiText.warpLinuxPackagePrerequisite,
        DesktopUiText.warpLinuxDnsPrerequisite,
        DesktopUiText.warpLinuxRuntimePrerequisite,
        DesktopUiText.warpLinuxTunPrerequisite,
    )

    @Test
    fun `each reason uses its own bundled translation without a Russian fallback`() {
        val translations = mapOf(
            "ru" to ("values" to "Устройство Linux TUN недоступно."),
            "en" to ("values-en" to "The Linux TUN device is unavailable."),
            "zh-CN" to ("values-zh-rCN" to "Linux TUN 设备不可用。"),
            "es" to ("values-es" to "El dispositivo TUN de Linux no está disponible."),
            "ar" to ("values-ar" to "جهاز TUN في Linux غير متاح."),
            "fr" to ("values-fr" to "Le périphérique TUN Linux est indisponible."),
            "hi" to ("values-hi" to "Linux TUN डिवाइस उपलब्ध नहीं है।"),
            "pt" to ("values-pt" to "O dispositivo TUN do Linux não está disponível."),
            "de" to ("values-de" to "Das Linux-TUN-Gerät ist nicht verfügbar."),
            "ja" to ("values-ja" to "Linux の TUN デバイスを使用できません。"),
        )
        val keys = listOf(
            "desktop_byedpi_linux_prerequisite",
            "desktop_warp_linux_package_prerequisite",
            "desktop_warp_linux_dns_prerequisite",
            "desktop_warp_linux_runtime_prerequisite",
            "desktop_warp_linux_tun_prerequisite",
        )
        assertEquals(DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty).toSet(), translations.keys)
        assertEquals(reasons.size, keys.size)
        var selectedLanguage = "ru"
        val state = DesktopLocalizedMessageState { selectedLanguage }
        state.value = reasons.joinToString("; ")
        translations.forEach { (language, expected) ->
            selectedLanguage = language
            val (qualifier, tun) = expected
            val path = "ozero-android-strings/$qualifier/strings_desktop_prerequisites.xml"
            val strings = requireNotNull(javaClass.classLoader.getResourceAsStream(path)) { path }
                .use { DesktopStrings.parse(it.readBytes().decodeToString()) }
            assertEquals(keys.toSet(), strings.keys, language)
            assertEquals(tun, strings.getValue("desktop_warp_linux_tun_prerequisite"), language)
            assertEquals(keys.joinToString("; ") { strings.getValue(it) }, state.value, language)
            reasons.zip(keys).forEach { (reason, key) ->
                val value = strings.getValue(key)
                assertEquals(value, DesktopStrings.get(key, language), "$language: $key")
                assertEquals(value, DesktopUiText.render(reason, language), "$language: $reason")
            }
        }
    }

    @Test
    fun `each Linux prerequisite has text for all supported languages`() {
        val languages = listOf("ru", "en", "zh-CN", "es", "ar", "fr", "hi", "pt", "de", "ja")
        reasons.forEach { reason ->
            val texts = languages.map { language -> DesktopUiText.render(reason, language) }
            assertEquals(languages.size, texts.distinct().size, reason)
            texts.forEach { text ->
                assertFalse(text.isBlank())
                assertFalse(text.contains(reason))
            }
        }
    }

    @Test
    fun `retained reasons render again when the selected language changes`() {
        val reason = listOf(DesktopUiText.warpLinuxDnsPrerequisite, DesktopUiText.warpLinuxTunPrerequisite)
            .joinToString("; ")
        val russian = DesktopUiText.render(reason, "ru")
        assertEquals(
            "Для DNS в WARP установите nftables или настройте systemd-resolved для управления системным DNS.; " +
                "Устройство Linux TUN недоступно.",
            russian,
        )
        val english = DesktopUiText.render(reason, "en")
        assertNotEquals(russian, english)
        assertEquals(russian, DesktopUiText.render(reason, "ru"))
        assertEquals("unrelated failure", DesktopUiText.render("unrelated failure", "en"))
    }

    @Test
    fun `Linux ByeDPI prerequisite preserves the Russian message`() {
        assertEquals(
            "Для запуска ByeDPI в Linux необходимо установить пакет Ozero с системной средой выполнения и сетевым помощником.",
            DesktopUiText.render(DesktopUiText.byeDpiLinuxPrerequisite, "ru"),
        )
        assertEquals(
            "Установите пакет Ozero для Debian/Ubuntu, включающий сетевой помощник.",
            DesktopUiText.render(DesktopUiText.warpLinuxPackagePrerequisite, "ru"),
        )
        assertEquals(
            "В пакете Ozero отсутствуют необходимые файлы среды выполнения AmneziaWG для Linux x64.",
            DesktopUiText.render(DesktopUiText.warpLinuxRuntimePrerequisite, "ru"),
        )
    }

    @Test
    fun `diagnostics retain known reason codes without allowing arbitrary failure text through`() {
        val reasons = listOf(DesktopUiText.warpLinuxDnsPrerequisite, DesktopUiText.warpLinuxTunPrerequisite)
            .joinToString("; ")
        assertEquals(reasons, DesktopConnectionDiagnostics.sanitizeMessage(reasons, "fallback"))
        assertEquals(
            DesktopUiText.byeDpiLinuxPrerequisite,
            DesktopConnectionDiagnostics.sanitizeMessage(DesktopUiText.byeDpiLinuxPrerequisite, "fallback"),
        )
        val injected = "${DesktopUiText.byeDpiLinuxPrerequisite}; private details"
        assertFalse(DesktopConnectionDiagnostics.sanitizeMessage(injected, "fallback").contains("private details"))
    }
}
