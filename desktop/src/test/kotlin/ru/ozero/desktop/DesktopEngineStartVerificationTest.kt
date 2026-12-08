package ru.ozero.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class DesktopEngineStartVerificationTest {
    @Test
    fun `unavailable IP metadata does not fail a healthy started session`() {
        var markVerifiedCalls = 0

        val result = verifyStartedDesktopEngineSession(Result.failure(IllegalStateException("offline"))) {
            markVerifiedCalls += 1
            true
        }

        assertTrue(result.sessionVerified)
        assertEquals(1, markVerifiedCalls)
        assertEquals(null, result.ipInfo)
    }

    @Test
    fun `IP metadata cannot verify a session that failed its independent check`() {
        val info = DesktopIpInfo("203.0.113.8", "Example Country", "XY", "Sample")

        val result = verifyStartedDesktopEngineSession(Result.success(info)) { false }

        assertFalse(result.sessionVerified)
        assertEquals(info, result.ipInfo)
    }
}
