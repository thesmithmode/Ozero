package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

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

    @Test
    fun `blank safe errors select cleanup-specific fallback messages`() {
        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "Не удалось запустить WARP."),
            warpStartupFailureOutcome(cleanupComplete = true, safeError = " \t"),
        )
        assertEquals(
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = false,
                message = "Не удалось полностью очистить WARP-сеанс. Нажмите «Отключить» повторно.",
            ),
            warpStartupFailureOutcome(cleanupComplete = false, safeError = ""),
        )
    }

    @Test
    fun `helper failure metadata survives nested causes without exposing unsafe messages`() {
        val failure = IllegalStateException(
            "private low level diagnostic",
            LinuxHelperBrokerException(
                "unsafe broker detail",
                errorCode = "route-conflict",
                conflictInterface = "wg-test0",
                conflictOwner = "external-vpn",
                handoverManager = "NetworkManager",
            ),
        )

        val outcome = warpStartupFailureOutcome(
            cleanupComplete = false,
            safeError = "safe user-facing message",
            failure = failure,
        )

        assertEquals(
            DesktopEngineStartOutcome.Failed(
                cleanupComplete = false,
                message = "safe user-facing message",
                errorCode = "route-conflict",
                conflictInterface = "wg-test0",
                conflictOwner = "external-vpn",
                handoverManager = "NetworkManager",
            ),
            outcome,
        )
        assertFalse(outcome.message.contains("unsafe"))
        assertFalse(outcome.message.contains("private"))
    }

    @Test
    fun `unrelated failures do not populate helper-only metadata`() {
        val outcome = warpStartupFailureOutcome(
            cleanupComplete = true,
            safeError = "connection failed",
            failure = IllegalArgumentException("invalid profile"),
        )

        assertEquals(
            DesktopEngineStartOutcome.Failed(cleanupComplete = true, message = "connection failed"),
            outcome,
        )
    }
}
