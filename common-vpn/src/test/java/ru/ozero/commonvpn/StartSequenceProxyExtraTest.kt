package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartSequenceProxyExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `auto proxy retries next candidate without notifying first failure`() = runTest {
        val failing = FakeEnginePlugin(
            id = EngineId.WARP,
            startResult = StartResult.Failure("warp unavailable"),
            capabilities = standaloneProxyCapabilities(),
        )
        val succeeding = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2130,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            failing,
            succeeding,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, failing.startedConfigs.size)
        assertEquals(1, succeeding.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
        verify(exactly = 1) { fixture.statsLogger.start() }
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `manual proxy with zero socks port stops chain and reports endpoint failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 0,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.SINGBOX,
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.SINGBOX,
                "engine does not expose local proxy endpoint",
            )
        }
    }

    @Test
    fun `manual proxy start failure reports runtime reason without health or stats`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.FPTN,
            startResult = StartResult.Failure("native missing"),
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.FPTN,
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.FPTN, "native missing") }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual proxy awaitReady timeout stops chain and reports proxy failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2124,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("not ready"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.WARP,
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "proxy awaitReady fail") }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `auto proxy zero socks retries next candidate without terminal failure`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 0,
            capabilities = standaloneProxyCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2137,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto proxy readiness timeout retries next candidate without terminal failure`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2138,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("slow proxy"),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2139,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `manual proxy success tolerates health monitor and session recorder failures`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2128,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.WARP,
            ),
            sessionStatsRecorder = FailingSessionStatsRecorder(),
        )
        coEvery { fixture.healthMonitor.start(any()) } throws IllegalStateException("proxy health down")

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertEquals(null, fixture.state.elapsedAnchorRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.WARP) }
        verify(exactly = 0) { fixture.engineWatchdog.startStagnationWatchdog(any()) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual proxy health monitor cancellation is rethrown`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2151,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.WARP,
            ),
        )
        coEvery { fixture.healthMonitor.start(any()) } throws CancellationException("cancel proxy health")

        assertFailsWith<CancellationException> {
            fixture.coordinator.run()
        }

        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `manual proxy success records proxy session id and skips stagnation watchdog`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2154,
            capabilities = standaloneProxyCapabilities(),
        )
        val recorder = RecordingSessionStatsRecorder()
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.WARP,
            ),
            sessionStatsRecorder = recorder,
        )

        fixture.coordinator.run()

        assertEquals(listOf("WARP:PROXY"), recorder.startedEngines)
        assertEquals(1L, fixture.state.sessionIdRef.get())
        assertEquals(
            SessionElapsedAnchor(1L, requireNotNull(fixture.tunnelController.connectedSession.value).elapsedStartMs),
            fixture.state.elapsedAnchorRef.get(),
        )
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.WARP) }
        verify(exactly = 0) { fixture.engineWatchdog.startPeerWatchdog(any()) }
        verify(exactly = 0) { fixture.engineWatchdog.startStagnationWatchdog(any()) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `auto proxy first candidate failure after connecting resets connecting state`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            startResult = StartResult.Failure("proxy failed after probing"),
            capabilities = standaloneProxyCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2164,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        val state = fixture.tunnelController.state.value
        assertIs<TunnelState.Connected>(state)
        assertEquals(EngineId.FPTN, state.engineId)
    }

    @Test
    fun `manual proxy session recorder failure still connects and starts monitors`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2167,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.WARP,
            ),
            sessionStatsRecorder = FailingSessionStatsRecorder(),
        )

        fixture.coordinator.run()

        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertEquals(null, fixture.state.elapsedAnchorRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        coVerify(exactly = 1) { fixture.healthMonitor.start(2167) }
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.WARP) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual proxy health monitor throws but watcher and stats still start`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2168,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.FPTN,
            ),
        )
        coEvery { fixture.healthMonitor.start(any()) } throws IllegalStateException("health down")

        fixture.coordinator.run()

        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.FPTN) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `auto proxy first candidate zero socks resets and final failure notifies last candidate`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 0,
            capabilities = standaloneProxyCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            startResult = StartResult.Failure("final failed"),
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.FPTN),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.FPTN, "final failed") }
    }
}
