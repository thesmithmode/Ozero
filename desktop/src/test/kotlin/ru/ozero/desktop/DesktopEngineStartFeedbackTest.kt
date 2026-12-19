package ru.ozero.desktop

import java.io.IOException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

class DesktopEngineStartFeedbackTest {
    @Test
    fun `successful and cancelled starts clear a prior error while a failed start preserves the reason`() {
        assertNull(engineStartError(DesktopEngineStartOutcome.Started, null, "fallback"))
        assertNull(engineStartError(DesktopEngineStartOutcome.Cancelled, null, "fallback"))
        for (clean in listOf(false, true)) {
            val result = DesktopEngineStartOutcome.Failed(clean, "engine message")
            assertEquals("engine message", engineStartError(result, null, "fallback"))
        }
    }

    @Test
    fun `missing outcomes and concurrent attempts select distinct engine fallbacks`() {
        val rejected = DesktopEngineStartOutcome.Rejected
        assertEquals("missing", engineStartError(null, null, "missing", rejected = "busy"))
        assertEquals("busy", engineStartError(rejected, null, "missing", rejected = "busy"))
        assertEquals("generic", engineStartError(rejected, null, "generic"))
    }

    @Test
    fun `exception takes priority and has its own safe default when the cause has no message`() {
        assertEquals("offline", engineStartError(null, IOException("offline"), "generic"))
        assertEquals("generic", engineStartError(null, IOException(), "generic"))
        assertEquals("unsafe", engineStartError(DesktopEngineStartOutcome.Started, IOException(), "generic", "unsafe"))
    }
}
