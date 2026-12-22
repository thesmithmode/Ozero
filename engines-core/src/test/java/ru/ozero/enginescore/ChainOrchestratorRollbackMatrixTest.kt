package ru.ozero.enginescore

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ChainOrchestratorRollbackMatrixTest {
    @Test
    fun `invalid tail port rolls back all started engines despite stop failures`() = runTest {
        val events = mutableListOf<String>()
        val head = RecordingPlugin(EngineId.BYEDPI, events)
        val middle = RecordingPlugin(EngineId.URNETWORK, events) { error("stop failed") }
        val tail = RecordingPlugin(EngineId.SINGBOX, events, port = 0) { awaitCancellation() }
        val orchestrator = ChainOrchestrator(setOf(head, middle, tail))
        val result = assertIs<ChainResult.Failure>(
            orchestrator.start(
                listOf(
                    ChainStep(head.id, EngineConfig.ByeDpi()),
                    ChainStep(middle.id, EngineConfig.Urnetwork(jwtToken = "")),
                    ChainStep(tail.id, EngineConfig.Singbox(byteArrayOf(), 0)),
                ),
            ),
        )

        assertEquals(2, result.failedAtIndex)
        assertEquals(3, result.rolledBack)
        assertEquals(
            listOf(
                "start:BYEDPI",
                "start:URNETWORK",
                "start:SINGBOX",
                "stop:SINGBOX",
                "stop:URNETWORK",
                "stop:BYEDPI",
            ),
            events,
        )
        assertEquals(emptyList(), orchestrator.activeEngines())
        orchestrator.stop()
        assertEquals(6, events.size)
        assertIs<ChainResult.Success>(orchestrator.start(listOf(ChainStep(head.id, EngineConfig.ByeDpi()))))
        orchestrator.stop()
    }

    @Test
    fun `rejecting standalone only chain stops existing engines before returning`() = runTest {
        val events = mutableListOf<String>()
        val head = RecordingPlugin(EngineId.BYEDPI, events)
        val telegram = RecordingPlugin(EngineId.TGWSS, events)
        val orchestrator = ChainOrchestrator(setOf(head, telegram))
        val step = ChainStep(head.id, EngineConfig.ByeDpi())
        assertIs<ChainResult.Success>(orchestrator.start(listOf(step)))
        val failure = assertIs<ChainResult.Failure>(
            orchestrator.start(listOf(step, ChainStep(telegram.id, EngineConfig.TelegramWss()))),
        )
        assertEquals(1, failure.failedAtIndex)
        assertEquals(1, failure.rolledBack)
        assertEquals(listOf("start:BYEDPI", "stop:BYEDPI"), events)
        assertEquals(emptyList(), orchestrator.activeEngines())
    }

    private class RecordingPlugin(
        override val id: EngineId,
        private val events: MutableList<String>,
        private val port: Int = 1080,
        private val stopAction: suspend () -> Unit = {},
    ) : EnginePlugin {
        override val capabilities = EngineCapabilities(true, false, false, false, false, true)
        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            events += "start:$id"
            return StartResult.Success(port)
        }
        override suspend fun stop() {
            events += "stop:$id"
            stopAction()
        }
        override fun stopTimeoutMs(): Long = 1
        override suspend fun probe(): ProbeResult = ProbeResult.Failure("unused")
        override fun stats(): Flow<EngineStats> = flowOf(EngineStats())
    }
}
