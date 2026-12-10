package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DesktopWarpStartOutcomeCauseTraversalTest {
    @Test
    fun `cyclic unrelated causes terminate without helper metadata`() {
        val outer = IllegalStateException("outer")
        val inner = IllegalArgumentException("inner")
        outer.initCause(inner)
        inner.initCause(outer)

        val outcome = warpStartupFailureOutcome(
            cleanupComplete = false,
            safeError = "safe failure",
            failure = outer,
        )

        assertEquals("safe failure", outcome.message)
        assertEquals(false, outcome.cleanupComplete)
        assertEquals(null, outcome.errorCode)
        assertEquals(null, outcome.conflictInterface)
        assertEquals(null, outcome.conflictOwner)
        assertEquals(null, outcome.handoverManager)
    }
}
