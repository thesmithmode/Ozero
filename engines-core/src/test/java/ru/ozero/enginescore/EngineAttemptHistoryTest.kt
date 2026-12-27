package ru.ozero.enginescore

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import java.util.concurrent.TimeUnit

class EngineAttemptHistoryTest {
    @Test
    fun failedEnginesAreSkippedOnSameNetworkWithoutChangingOrderUntilExpiry() {
        var now = 0L
        val history = EngineAttemptHistory { now }
        val order = listOf(EngineId.WARP, EngineId.BYEDPI, EngineId.SINGBOX)
        history.failed("network-a", EngineId.BYEDPI)
        assertEquals(listOf(EngineId.WARP, EngineId.SINGBOX), history.candidates("network-a", order))
        assertEquals(order, history.candidates("network-b", order))
        now += TimeUnit.MINUTES.toNanos(10)
        assertEquals(order, history.candidates("network-a", order))
    }

    @Test
    fun successClearsFailureAndIsRememberedOnlyOnSameNetworkUntilExpiry() {
        var now = 0L
        val history = EngineAttemptHistory { now }
        history.failed(1, EngineId.WARP)
        history.succeeded(1, EngineId.WARP)
        assertEquals(listOf(EngineId.WARP), history.candidates(1, listOf(EngineId.WARP)))
        assertEquals(EngineId.WARP, history.lastSucceeded(1))
        assertNull(history.lastSucceeded(2))
        now += TimeUnit.MINUTES.toNanos(10)
        assertNull(history.lastSucceeded(1))
    }

    @Test
    fun subsequentFailureClearsSuccessAndRepeatedFailureExtendsSkip() {
        var now = 0L
        val history = EngineAttemptHistory { now }
        history.succeeded(1, EngineId.WARP)
        history.failed(1, EngineId.WARP)
        assertNull(history.lastSucceeded(1))
        now += TimeUnit.MINUTES.toNanos(9)
        history.failed(1, EngineId.WARP)
        now += TimeUnit.MINUTES.toNanos(2)
        assertEquals(emptyList<EngineId>(), history.candidates(1, listOf(EngineId.WARP)))
    }

    @Test
    fun configurationChangeClearsOnlyAffectedFailuresWithoutReordering() {
        val history = EngineAttemptHistory { 0L }
        history.failed(1, EngineId.WARP)
        history.failed(1, EngineId.BYEDPI)
        history.failed(2, EngineId.WARP)
        history.clear(1, EngineId.WARP)
        assertEquals(listOf(EngineId.WARP), history.candidates(1, listOf(EngineId.WARP, EngineId.BYEDPI)))
        assertEquals(emptyList<EngineId>(), history.candidates(2, listOf(EngineId.WARP)))
        history.clearAll()
        assertEquals(listOf(EngineId.WARP), history.candidates(2, listOf(EngineId.WARP)))
    }
}
