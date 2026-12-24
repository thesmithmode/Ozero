package ru.ozero.desktop.vpn.core

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException

internal class DesktopNativeStartupFailureOutcomeTest {
    @Test
    fun `FPTN preserves actual typed route conflict and cleanup disposition`() {
        val cause = LinuxHelperBrokerException(
            "safe failure", errorCode = "ROUTE_CONFLICT",
            conflictInterface = "tun0", conflictOwner = "Karing", handoverManager = "systemd",
        )
        for (cleaned in listOf(true, false)) {
            val outcome = nativeStartupFailureOutcome("FPTN", cleaned, "Обнаружен конфликт", IOException(cause))
            assertEquals(cleaned, outcome.cleanupComplete)
            assertEquals("Обнаружен конфликт", outcome.message)
            assertEquals("ROUTE_CONFLICT", outcome.errorCode)
            assertEquals("tun0", outcome.conflictInterface)
            assertEquals("Karing", outcome.conflictOwner)
            assertEquals("systemd", outcome.handoverManager)
        }
    }

    @Test
    fun `authorization failure is not replaced by generic FPTN startup error`() {
        val failure = LinuxHelperBrokerException("Polkit", errorCode = "AUTH_AGENT_NO_PROMPT")
        val outcome = nativeStartupFailureOutcome("FPTN", true, "Polkit", failure)
        assertTrue(outcome.cleanupComplete)
        assertEquals("Polkit", outcome.message)
        assertEquals("AUTH_AGENT_NO_PROMPT", outcome.errorCode)
        val cleanup = nativeStartupFailureOutcome("FPTN", false, null, null)
        assertFalse(cleanup.cleanupComplete)
        assertTrue("FPTN" in cleanup.message && "Отключить" in cleanup.message)
    }
}
