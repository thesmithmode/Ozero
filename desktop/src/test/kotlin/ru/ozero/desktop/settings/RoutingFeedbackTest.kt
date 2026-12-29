package ru.ozero.desktop.settings

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class RoutingFeedbackTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `direct route warning uses the selected language`() {
        val warning = DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE
        assertEquals(warning, routingFeedbackText(warning, "ru"))
        assertEquals(
            "On Windows, a direct route is unavailable: the kill switch allows traffic only through VPN.",
            routingFeedbackText(warning, "en"),
        )
        for (language in DesktopStrings.SUPPORTED_TAGS.filter { it.isNotEmpty() && it != "ru" }) {
            assertTrue(routingFeedbackText(warning, language).isNotBlank())
            assertFalse(routingFeedbackText(warning, language) == warning)
        }
    }

    @Test
    fun `routing failures use translated feedback for every supported language`() {
        val messages = listOf(
            DesktopRoutingEditorState.LOAD_FAILED, DesktopRoutingEditorState.SAVE_FAILED,
            DesktopRoutingEditorState.INVALID_CHANGE, DesktopRoutingEditorState.EMPTY_GROUP_MESSAGE,
        ) + listOf(
            "Routing policy JSON is invalid", "Routing policy version is unsupported",
            "Routing policy JSON exceeds the size limit", "Domains must be canonical",
            "Domain suffixes must be canonical", "Domain selector is invalid",
            "IP networks must be canonical CIDR prefixes", "Domain keywords must not contain whitespace",
            "Domain regex is invalid", "Process names must be file names", "Process paths must be absolute",
        ).map { routingFailureMessage(IllegalArgumentException(it), DesktopRoutingEditorState.INVALID_CHANGE) }
        for (message in messages) {
            assertEquals(message, routingFeedbackText(message, "ru"))
            for (language in DesktopStrings.SUPPORTED_TAGS.filter { it.isNotEmpty() && it != "ru" }) {
                val translated = routingFeedbackText(message, language)
                assertTrue(translated.isNotBlank())
                assertFalse(translated == message)
            }
        }
        val keys = listOf(
            "load", "change", "empty", "json", "version", "domains", "suffix", "domain", "cidr",
            "keyword", "regex", "process", "path",
        )
            .map { "routing_feedback_$it" } + listOf("routing_direct_unavailable", "routing_region_save_failed")
        for (language in DesktopStrings.SUPPORTED_TAGS.filter(String::isNotEmpty)) {
            for (key in keys) assertTrue(DesktopStrings.getExact(key, language).isNotBlank())
        }
    }

    @Test
    fun `invalid import is safe and a corrected import clears the error`() {
        val file = root.resolve("policy.json")
        val state = DesktopRoutingEditorState(DesktopRoutingPolicyStore(file), "Linux")
        val original = state.exportJson()
        assertFalse(state.importJson("{bad-secret"))
        assertEquals(
            "Некорректный JSON. Проверьте синтаксис и повторите импорт.",
            state.error,
        )
        assertFalse(Files.exists(file))
        assertEquals(original, state.exportJson())
        assertTrue(state.importJson(original))
        assertNull(state.error)
        assertTrue(Files.exists(file))
    }

    @Test
    fun `unknown diagnostics never expose input or internal paths`() {
        val fallback = DesktopRoutingEditorState.INVALID_CHANGE
        val details = listOf("secret /private/path", "Domain selector is invalid: secret", "Неверный порт: secret")
        for (detail in details) {
            assertEquals(fallback, routingFailureMessage(IllegalArgumentException(detail), fallback))
        }
    }

    @Test
    fun `known validation failures have actionable Russian messages`() {
        val fallback = DesktopRoutingEditorState.INVALID_CHANGE
        val messages = mapOf(
            "Routing policy JSON is invalid" to
                "Некорректный JSON. Проверьте синтаксис и повторите импорт.",
            "Routing policy version is unsupported" to "Версия JSON не поддерживается.",
            "Routing policy JSON exceeds the size limit" to
                "JSON превышает допустимый размер.",
            "Domains must be canonical" to
                "Домены должны быть в каноническом формате.",
            "Domain suffixes must be canonical" to "Проверьте суффиксы доменов.",
            "Domain selector is invalid" to "Проверьте доменное имя.",
            "Domain selector must not be an IP address" to "Проверьте доменное имя.",
            "IP networks must be canonical CIDR prefixes" to "Проверьте IP-адреса и подсети.",
            "Domain keywords must not contain whitespace" to
                "Ключевые слова не должны содержать пробелы.",
            "Domain regex is invalid" to "Проверьте регулярное выражение домена.",
            "Process names must be file names" to "Укажите имя файла процесса.",
            "Process paths must be absolute" to "Укажите абсолютный путь к процессу.",
            ru.ozero.desktop.vpn.routing.RoutingConfigSingboxCompiler.DIRECT_UNAVAILABLE to
                DesktopRoutingEditorState.DIRECT_UNAVAILABLE_MESSAGE,
        )
        for ((detail, expected) in messages) {
            assertEquals(expected, routingFailureMessage(IllegalArgumentException(detail), fallback))
        }
    }

    @Test
    fun `clearing action feedback preserves the blocking reason until a successful save`() {
        val file = root.resolve("policy.json")
        Files.writeString(file, "{")
        val state = DesktopRoutingEditorState(DesktopRoutingPolicyStore(file), "Linux")
        assertFalse(state.valid)
        state.showMessage(null)
        assertEquals(DesktopRoutingEditorState.LOAD_FAILED, state.error)
        assertFalse(state.importJson("{bad"))
        state.showMessage(null)
        assertEquals(DesktopRoutingEditorState.LOAD_FAILED, state.error)
        Files.delete(file)
        Files.createDirectory(file)
        assertFalse(state.setPrivateDirect(false))
        val saveError = state.error
        state.showMessage(null)
        assertEquals(saveError, state.error)
        assertFalse(state.valid)
        Files.delete(file)
        assertTrue(state.setPrivateDirect(false))
        assertTrue(state.valid)
        assertNull(state.error)
    }
}
