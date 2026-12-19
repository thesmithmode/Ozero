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
    fun `invalid import is safe and a corrected import clears the error`() {
        val file = root.resolve("policy.json")
        val state = DesktopRoutingEditorState(DesktopRoutingPolicyStore(file), "Linux")
        val original = state.exportJson()
        assertFalse(state.importJson("{bad-secret"))
        assertEquals("Некорректный JSON. Проверьте синтаксис и повторите импорт.", state.error)
        assertFalse(Files.exists(file))
        assertEquals(original, state.exportJson())
        assertTrue(state.importJson(original))
        assertNull(state.error)
        assertTrue(Files.exists(file))
    }

    @Test
    fun `unknown diagnostics never expose input or internal paths`() {
        val fallback = DesktopRoutingEditorState.INVALID_CHANGE
        for (detail in listOf("secret /private/path", "Domain selector is invalid: secret", "Неверный порт: secret")) {
            assertEquals(fallback, routingFailureMessage(IllegalArgumentException(detail), fallback))
        }
    }

    @Test
    fun `known validation failures have actionable Russian messages`() {
        val fallback = DesktopRoutingEditorState.INVALID_CHANGE
        assertEquals("Проверьте регулярное выражение домена.", routingFailureMessage(IllegalArgumentException("Domain regex is invalid"), fallback))
        assertEquals("Укажите абсолютный путь к процессу.", routingFailureMessage(IllegalArgumentException("Process paths must be absolute"), fallback))
        assertEquals("Версия JSON не поддерживается.", routingFailureMessage(IllegalArgumentException("Routing policy version is unsupported"), fallback))
    }
}
