package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator.Result

internal class DesktopAutoConnectFeedbackTest {
    @Test
    fun `exhausted attempts retain the actual failure`() {
        assertEquals(
            "Не удалось подключиться: Нет сети", autoConnectFeedback(Result.Exhausted("Нет сети"), null)?.render("ru"),
        )
    }

    @Test
    fun `cancel and success are silent but incomplete attempts and cleanup failures are visible`() {
        fun feedback(result: Result?, failure: Throwable? = null) =
            autoConnectFeedback(result, failure)?.render("ru")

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
