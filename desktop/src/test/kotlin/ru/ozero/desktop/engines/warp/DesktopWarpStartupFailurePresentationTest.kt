package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class DesktopWarpStartupFailurePresentationTest {
    @Test
    fun `startup failure presents the safe route conflict reason`() {
        val error =
            "Обнаружено правило маршрутизации другого VPN. " +
                "Отключите другой VPN и повторите подключение; " +
                "Ozero не менял чужие маршруты."

        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = error),
            warpStartupFailureOutcome(cleanupComplete = true, safeError = error),
        )
    }

    @Test
    fun `pending cleanup preserves its safe reason and incomplete status`() {
        val error =
            "Не удалось полностью очистить WARP tunnel/route lease. " +
                "Нажмите «Отключить» повторно."

        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = false, message = error),
            warpStartupFailureOutcome(cleanupComplete = false, safeError = error),
        )
    }

    @Test
    fun `startup failure uses a safe fallback when no connection reason is available`() {
        assertEquals(
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = true,
                message = "Не удалось запустить WARP.",
            ),
            warpStartupFailureOutcome(cleanupComplete = true, safeError = null),
        )
    }
}
