package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceProxyStartupTest : StartSequenceFixture() {

    @Test
    fun `manual proxy success starts engine, health monitor, stats logger and session`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 2080,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.SINGBOX,
                killswitchEnabled = true,
            ),
        )

        fixture.coordinator.run()

        assertEquals(listOf(false), fixture.killswitchValues)
        assertEquals(1, engine.startedConfigs.size)
        coVerify(exactly = 1) { fixture.healthMonitor.start(2080) }
        verify(exactly = 1) { fixture.statsLogger.start() }
        assertEquals(listOf("SINGBOX:PROXY"), fixture.sessionRecorder.startedEngines)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertEquals(2080, (fixture.tunnelController.state.value as TunnelState.Connected).socksPort)
        assertFalse(fixture.stopRequested.get())
    }

    @Test
    fun `manual proxy without standalone capability fails before starting chain`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(providesLocalSocksWithoutUpstream = false),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.BYEDPI),
        )

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.contains("no engine reachable") },
            )
        }
        assertIs<TunnelState.Failed>(fixture.tunnelController.state.value)
    }

    @Test
    fun `proxy awaitReady timeout stops chain and reports engine failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2090,
            readyResult = EnginePlugin.ReadyResult.Timeout("probe timeout"),
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.FPTN),
        )

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.FPTN, "proxy awaitReady fail") }
        coVerify(exactly = 0) { fixture.healthMonitor.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `auto proxy retries next candidate without terminal failure for first runtime failure`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            startResult = StartResult.Failure("first failed"),
            capabilities = standaloneProxyCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 2100,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.SINGBOX),
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertEquals(2100, (fixture.tunnelController.state.value as TunnelState.Connected).socksPort)
    }

    @Test
    fun `manual proxy success with zero port stops chain and reports local proxy failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 0,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.SINGBOX),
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
        coVerify(exactly = 0) { fixture.healthMonitor.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual proxy health monitor throw still completes startup`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 2101,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.SINGBOX),
        )
        coEvery { fixture.healthMonitor.start(2101) } throws IllegalStateException("health down")

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        val connected = assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertEquals(EngineId.SINGBOX, connected.engineId)
        verify(exactly = 1) { fixture.statsLogger.start() }
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.SINGBOX) }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `unexpected chain exception reports terminal failure without publishing a proxy endpoint`() = runTest {
        val engine = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val chain = mockk<ChainOrchestrator>()
        coEvery { chain.start(any()) } throws IllegalStateException("orchestrator unavailable")
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id),
            chainOrchestrator = chain,
        )

        fixture.coordinator.run()

        assertTrue(fixture.stopRequested.get())
        assertEquals(TunnelState.Failed(engine.id, "timeout"), fixture.tunnelController.state.value)
        assertEquals(null, fixture.tunnelController.activeSocksRoute())
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(engine.id, "timeout") }
        verify(exactly = 0) { fixture.statsLogger.start() }
        coVerify(exactly = 0) { fixture.healthMonitor.start(any()) }
    }
}
