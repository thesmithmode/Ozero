package ru.ozero.enginescore

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ChainOrchestratorRetryCleanupTest {
    @Test
    fun failedRetryCleanupPreventsStartingAnotherEngine() = runTest {
        val plugin = Stoppable { error("stop failed") }
        val orchestrator = ChainOrchestrator(setOf(plugin))
        val step = ChainStep(plugin.id, EngineConfig.ByeDpi())
        assertTrue(orchestrator.start(listOf(step)) is ChainResult.Success)
        assertFalse(orchestrator.stopForRetry())
        assertTrue(orchestrator.start(listOf(step)) is ChainResult.Failure)
    }

    @Test
    fun normalStopRetainsUnconfirmedRetryCleanupUntilItSucceeds() = runTest {
        val plugin = Stoppable { }
        plugin.confirmed = false
        val orchestrator = ChainOrchestrator(setOf(plugin))
        val step = ChainStep(plugin.id, EngineConfig.ByeDpi())
        assertTrue(orchestrator.start(listOf(step)) is ChainResult.Success)
        assertFalse(orchestrator.stopForRetry())
        orchestrator.stop()
        orchestrator.stop()
        assertTrue(orchestrator.start(listOf(step)) is ChainResult.Failure)
        plugin.confirmed = true
        orchestrator.stop()
        assertTrue(orchestrator.start(listOf(step)) is ChainResult.Success)
    }

    @Test
    fun unconfirmedStopBlocksRetryUntilNormalCleanupSucceeds() = runTest {
        val plugin = Stoppable { }
        plugin.confirmed = false
        val orchestrator = ChainOrchestrator(setOf(plugin))
        orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi())))
        assertFalse(orchestrator.stopForRetry())
        assertFalse(orchestrator.stopForRetry())
        plugin.confirmed = true
        orchestrator.stop()
        assertTrue(orchestrator.stopForRetry())
    }

    @Test
    fun failedCleanupBlocksRetryAndIsRetriedByNormalStop() = runTest {
        val plugin = Stoppable { attempt -> if (attempt == 1) error("failed") }
        val orchestrator = ChainOrchestrator(setOf(plugin))
        orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi())))
        assertFalse(orchestrator.stopForRetry())
        assertFalse(orchestrator.stopForRetry())
        assertEquals(1, plugin.stopCalls)
        orchestrator.stop()
        assertEquals(2, plugin.stopCalls)
        assertTrue(orchestrator.stopForRetry())
    }

    @Test
    fun timedOutCleanupBlocksRetryAndRemainsAvailableForShutdown() = runTest {
        val plugin = Stoppable { attempt -> if (attempt == 1) awaitCancellation() }
        val orchestrator = ChainOrchestrator(setOf(plugin))
        orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi())))
        assertFalse(orchestrator.stopForRetry())
        orchestrator.stop()
        assertEquals(2, plugin.stopCalls)
    }

    @Test
    fun externalCancellationPropagatesAndRetainsUnfinishedCleanup() = runTest {
        val plugin = Stoppable { attempt -> if (attempt == 1) throw CancellationException("cancelled") }
        val orchestrator = ChainOrchestrator(setOf(plugin))
        orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi())))
        assertFailsWith<CancellationException> { orchestrator.stopForRetry() }
        assertFalse(orchestrator.stopForRetry())
        orchestrator.stop()
        assertEquals(2, plugin.stopCalls)
    }

    @Test
    fun failedStartIsStoppedBeforeAnotherAttemptAndFailedStopBlocksRetry() = runTest {
        var stops = 0
        val plugin = StartingFailure(
            onStart = { StartResult.Failure("failed") },
            onStop = { if (++stops == 1) error("cleanup failed") },
        )
        val orchestrator = ChainOrchestrator(setOf(plugin))
        val result = orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi())))
        assertEquals(0, (result as ChainResult.Failure).rolledBack)
        assertEquals(1, stops)
        assertFalse(orchestrator.stopForRetry())
        orchestrator.stop()
        assertEquals(2, stops)
    }

    @Test
    fun thrownStartAndCancelledStartBothStopPartiallyStartedPlugin() = runTest {
        for (cancel in listOf(false, true)) {
            var stops = 0
            val plugin = StartingFailure(
                onStart = { if (cancel) throw CancellationException("cancelled") else error("start failed") },
                onStop = { stops++ },
            )
            val orchestrator = ChainOrchestrator(setOf(plugin))
            if (cancel) {
                assertFailsWith<CancellationException> {
                    orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi())))
                }
            } else {
                assertTrue(
                    orchestrator.start(listOf(ChainStep(plugin.id, EngineConfig.ByeDpi()))) is ChainResult.Failure,
                )
            }
            assertEquals(1, stops)
        }
    }

    private class StartingFailure(
        private val onStart: suspend () -> StartResult,
        private val onStop: suspend () -> Unit,
    ) : EnginePlugin {
        override val id = EngineId.BYEDPI
        override val capabilities = EngineCapabilities(true, false, false, false, false, true)
        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult = onStart()
        override suspend fun stop() = onStop()
        override suspend fun probe(): ProbeResult = ProbeResult.Failure("unused")
        override fun stats(): Flow<EngineStats> = emptyFlow()
    }

    private class Stoppable(private val onStop: suspend (Int) -> Unit) : EnginePlugin {
        override val id = EngineId.BYEDPI
        override val capabilities = EngineCapabilities(true, false, false, false, false, true)
        var stopCalls = 0
        var confirmed = true
        override fun isStoppedForRetry() = confirmed
        override fun stopTimeoutMs() = 1L
        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult = StartResult.Success(1080)
        override suspend fun stop() {
            onStop(++stopCalls)
        }
        override suspend fun probe(): ProbeResult = ProbeResult.Failure("unused")
        override fun stats(): Flow<EngineStats> = emptyFlow()
    }
}
