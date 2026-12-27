package ru.ozero.app.ui.strategy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class StrategyTestSettingsSharedTest {
    @Test
    fun `scan settings retain android defaults and bound inputs`() {
        val defaults = StrategyTestSettings()
        assertEquals(1, defaults.requestsPerDomain)
        assertEquals(20, defaults.concurrentLimit)
        assertEquals(5, defaults.timeoutSeconds)
        assertEquals(500L, defaults.delayBetweenMs)
        assertEquals(true, defaults.evolutionMode)

        val normalized = defaults.copy(
            requestsPerDomain = 0,
            concurrentLimit = 51,
            timeoutSeconds = 16,
            delayBetweenMs = -1,
            evolutionPopulationSize = 2,
            evolutionEliteCount = 3,
            evolutionMutationRate = Float.NaN,
        ).normalized()
        assertEquals(1, normalized.requestsPerDomain)
        assertEquals(50, normalized.concurrentLimit)
        assertEquals(15, normalized.timeoutSeconds)
        assertEquals(0L, normalized.delayBetweenMs)
        assertEquals(2, normalized.evolutionEliteCount)
        assertEquals(0.2f, normalized.evolutionMutationRate)
    }
}
