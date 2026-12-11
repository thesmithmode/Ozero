package ru.ozero.enginebyedpi.strategy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineCapabilities
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult as EngineProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AutoStrategyPickerLifecycleMatrixTest {
    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `start timeout records an empty score cleans up and continues to the next strategy`() = runTest {
        var starts = 0
        var stops = 0
        val engine = fakeEngine(
            startAction = {
                starts++
                if (starts == 1) awaitCancellation()
                StartResult.Success(socksPort = 1080)
            },
            stopAction = {
                stops++
                if (stops == 1) error("cleanup fallback must not stop later strategies")
            },
        )
        val picker = AutoStrategyPicker(
            byeDpiEngine = engine,
            probeClient = fakeProbe { ProbeResult("ok", success = true, durationMs = 12L) },
            strategies = listOf(ByeDpiStrategy("-timeout"), ByeDpiStrategy("-working")),
            sites = listOf("ok"),
            perStrategyStartTimeoutMs = 25L,
            betweenDelayMs = 0L,
        )

        val result = picker.pickBest()

        val success = assertIs<PickResult.Success>(result)
        assertEquals("-working", success.winner.strategy.command)
        val timedOut = success.ranked.single { it.strategy.command == "-timeout" }
        assertEquals(0, timedOut.totalProbes)
        assertEquals(0, timedOut.successCount)
        assertEquals(0L, timedOut.avgDurationMs)
        assertEquals(2, starts)
        assertEquals(2, stops)
        assertEquals(25L, testScheduler.currentTime)
    }

    @Test
    fun `probe exception propagates after stopping the started engine`() = runTest {
        var stopCalls = 0
        val engine = fakeEngine(
            startAction = { StartResult.Success(socksPort = 1080) },
            stopAction = { stopCalls++ },
        )
        val picker = AutoStrategyPicker(
            byeDpiEngine = engine,
            probeClient = fakeProbe { throw IllegalStateException("synthetic probe exception") },
            strategies = listOf(ByeDpiStrategy("-only")),
            sites = listOf("broken"),
            betweenDelayMs = 0L,
        )

        val failure = assertFailsWith<IllegalStateException> { picker.pickBest() }

        assertEquals("synthetic probe exception", failure.message)
        assertEquals(1, stopCalls)
    }

    @Test
    fun `failed startup with failed cleanup is scored as zero and next strategy can succeed`() = runTest {
        var starts = 0
        var stops = 0
        val engine = fakeEngine(
            startAction = {
                starts++
                if (starts == 1) {
                    StartResult.Failure("first start failed")
                } else {
                    StartResult.Success(socksPort = 1080)
                }
            },
            stopAction = {
                stops++
                if (stops == 1) error("first cleanup failed")
            },
        )
        val picker = AutoStrategyPicker(
            byeDpiEngine = engine,
            probeClient = fakeProbe { ProbeResult("ok", success = true, durationMs = 9L) },
            strategies = listOf(ByeDpiStrategy("-broken"), ByeDpiStrategy("-good")),
            sites = listOf("ok"),
            betweenDelayMs = 0L,
        )

        val result = picker.pickBest()

        val success = assertIs<PickResult.Success>(result)
        assertEquals("-good", success.winner.strategy.command)
        val failed = success.ranked.single { it.strategy.command == "-broken" }
        assertEquals(0, failed.totalProbes)
        assertEquals(0, failed.successCount)
        assertTrue(success.ranked.first().successRate > failed.successRate)
        assertEquals(2, stops)
    }

    private fun fakeEngine(
        startAction: suspend (EngineConfig) -> StartResult,
        stopAction: suspend () -> Unit,
    ) = object : EnginePlugin {
        override val id = EngineId.BYEDPI
        override val capabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = false,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
        )

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult = startAction(config)
        override suspend fun stop() = stopAction()
        override suspend fun probe(): EngineProbeResult = EngineProbeResult.Success(latencyMs = 0L)
        override fun stats() = kotlinx.coroutines.flow.flowOf(EngineStats())
    }

    private fun fakeProbe(probe: suspend (String) -> ProbeResult) = object : SocksProbeClient {
        override suspend fun probe(site: String): ProbeResult = probe(site)
    }
}
