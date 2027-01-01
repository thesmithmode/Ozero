package ru.ozero.app.logging

import org.junit.jupiter.api.Test
import ru.ozero.logging.LegacyLogRedaction
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LegacyLogRotationTest {
    @Test
    fun missingArchiveSuppressesAmbiguousLinesUntilANewRecord() {
        val state = LegacyLogRedaction.UnknownRotation()
        assertNull(state.line("  continuation"))
        assertEquals("INFO [app] ready", state.line("INFO [app] ready"))
        assertEquals("Authorization: <redacted>", state.line("Authorization:"))
        assertEquals("<redacted>", state.line("  secret"))
    }

    @Test
    fun ambiguousBearerStillAdvancesEveryPossibleContinuation() {
        val state = LegacyLogRedaction.UnknownRotation()
        assertNull(state.line("  Bearer"))
        assertNull(state.line("opaque"))
        assertEquals("ordinary", state.line("ordinary"))
    }

    @Test
    fun missingArchiveMayEndInsideAHostArray() {
        val state = LegacyLogRedaction.UnknownRotation()
        assertNull(state.line("\"hidden\","))
        assertNull(state.line("]"))
        assertEquals("WARN [app] recovered", state.line("WARN [app] recovered"))
    }
}
