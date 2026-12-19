package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator.Result

internal class DesktopAutoConnectFeedbackTest {
    @Test
    fun `only automatic attempts can suggest an eligible alternative that needs user consent`() {
        val result = Result.Exhausted("Нет сети")
        val priority = listOf("WARP", "URNETWORK")
        val basic = "Не удалось подключиться: Нет сети"
        assertEquals(basic, autoConnectFeedback(result, null, "WARP", priority, false) { true })
        assertEquals(basic, autoConnectFeedback(result, null, null, listOf("WARP"), false) { true })
        assertEquals(basic, autoConnectFeedback(result, null, null, priority, false) { false })
        assertEquals(basic, autoConnectFeedback(result, null, null, priority, true) { true })
        assertEquals(
            "$basic Для попытки через URnetwork откройте Настройки → URnetwork и ознакомьтесь с условиями.",
            autoConnectFeedback(result, null, null, priority, false) { it == "URNETWORK" },
        )
    }

    @Test
    fun `cancel and success are silent but incomplete attempts and cleanup failures are visible`() {
        fun feedback(result: Result?, failure: Throwable? = null) =
            autoConnectFeedback(result, failure, null, emptyList(), false) { error("Unexpected fallback") }

        assertNull(feedback(Result.Cancelled))
        assertNull(feedback(Result.Connected("WARP")))
        assertEquals("Очистка не завершена", feedback(Result.Blocked("WARP", "Очистка не завершена")))
        assertEquals("Auto-подключение уже выполняется.", feedback(Result.AlreadyRunning))
        assertEquals("Не удалось подключиться.", feedback(null))
        assertEquals(
            "Не удалось получить безопасный результат подключения. Очистите текущий сеанс перед повтором.",
            feedback(null, IllegalStateException("private runtime detail")),
        )
    }
}
