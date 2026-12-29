package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.spyk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartSequenceRuntimeFailureTest : StartSequenceFixture() {
    @Test
    fun `native tunnel cancellation propagates without reporting an engine failure`() = runTest {
        val engine = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = engine.id),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } throws CancellationException("startup cancelled")

        val cancellation = assertFailsWith<CancellationException> { fixture.coordinator.run() }

        assertEquals("startup cancelled", cancellation.message)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `exception while stopping a failed candidate prevents automatic fallback`() = runTest {
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("unreachable"),
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val chain = spyk(ChainOrchestrator(setOf(first, second)))
        coEvery { chain.stopForRetry() } throws IllegalStateException("cleanup unavailable")
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            chainOrchestrator = chain,
            network = { 1 },
        )

        fixture.coordinator.run()

        coVerify(exactly = 1) { chain.stopForRetry() }
        assertTrue(second.startedConfigs.isEmpty())
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

    @Test
    fun `failure after configuration revision changes is not remembered`() = runTest {
        var revision = 1L
        val history = EngineAttemptHistory { 0L }
        val engine = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("unreachable"),
            onStop = { revision++ },
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id),
            history = history,
            network = { 1 },
            configRevision = { revision },
        )

        fixture.coordinator.run()

        assertEquals(2L, revision)
        assertEquals(listOf(engine.id), history.candidates(1, listOf(engine.id)))
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(engine.id, "proxy awaitReady fail") }
    }
}
