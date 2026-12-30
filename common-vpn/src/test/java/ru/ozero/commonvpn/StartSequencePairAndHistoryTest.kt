package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequencePairAndHistoryTest : StartSequenceFixture() {

    @Test
    fun `explicit singbox pair starts byedpi then singbox through its SOCKS port`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 3101, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(
            EngineId.SINGBOX,
            3102,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.SINGBOX,
                singboxUseByeDpiUpstream = true,
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        fixture.coordinator.run()
        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(Upstream.Socks5("127.0.0.1", 3101), second.startedUpstreams.single())
        verify(exactly = 1) { fixture.tunnelGateway.start(match { it.socksPort == 3102 }) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `explicit singbox pair fails closed when byedpi is unavailable`() = runTest {
        val singbox = FakeEnginePlugin(
            EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(
            singbox,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.SINGBOX,
                singboxUseByeDpiUpstream = true,
            ),
        )
        fixture.coordinator.run()
        assertEquals(0, singbox.startedConfigs.size)
    }

    @Test
    fun `manual byedpi remains single engine when singbox pair is enabled`() = runTest {
        val byedpi = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val singbox = FakeEnginePlugin(
            EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(
            byedpi,
            singbox,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.BYEDPI,
                singboxUseByeDpiUpstream = true,
            ),
        )
        fixture.coordinator.run()
        assertEquals(1, byedpi.startedConfigs.size)
        assertEquals(0, singbox.startedConfigs.size)
    }

    @Test
    fun `auto history skips same-network failed engines without changing order`() = runTest {
        val history = EngineAttemptHistory { 0L }
        history.failed(1, EngineId.BYEDPI)
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            history = history,
            network = { 1 },
        )
        fixture.coordinator.run()
        assertEquals(0, first.startedConfigs.size)
        assertEquals(0, first.configBuilds)
        assertEquals(0, first.preflightCalls)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(EngineId.WARP, history.lastSucceeded(1))
    }

    @Test
    fun `changed network during failed start does not try another engine or cache the failure`() = runTest {
        var network = 1
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
            onStart = { network = 2 },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { network },
        )
        fixture.coordinator.run()
        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
    }

    @Test
    fun `changed network during successful start terminates without next engine`() = runTest {
        var network = 1
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStart = { network = 2 },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { network },
        )
        fixture.coordinator.run()
        assertTrue(fixture.stopRequested.get())
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `changing automatic selection to manual during successful startup terminates stale session`() = runTest {
        val initial = SettingsModel(
            trafficMode = TrafficMode.PROXY,
            engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
        )
        val settings = MutableStateFlow(initial)
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStart = { settings.value = initial.copy(manualEngine = EngineId.WARP) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(first, second, settings = initial, settingsFlow = settings, network = { 1 })
        fixture.coordinator.run()
        assertTrue(fixture.stopRequested.get())
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `manual success clears the prior failure on its network`() = runTest {
        val history = EngineAttemptHistory { 0L }
        history.failed(1, EngineId.BYEDPI)
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = first.id),
            history = history,
            network = { 1 },
        )
        fixture.coordinator.run()
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
    }

    @Test
    fun `explicit pair verifies the route through singbox and monitors it in both modes`() = runTest {
        for (mode in listOf(TrafficMode.TUN, TrafficMode.PROXY)) {
            val (fixture, singbox) = explicitPairFixture(mode, ProbeResult.Success(1L))
            fixture.coordinator.run()
            assertEquals(1, singbox.probeCalls)
            assertEquals(Upstream.Socks5("127.0.0.1", 3101), singbox.startedUpstreams.single())
            assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
            verify(exactly = 1) {
                fixture.engineWatchdog.startRoutedProbeWatchdog(EngineId.SINGBOX, EngineId.SINGBOX)
            }
        }
    }

    @Test
    fun `local listeners alone cannot publish an explicit pair with a broken route`() = runTest {
        for (mode in listOf(TrafficMode.TUN, TrafficMode.PROXY)) {
            val (fixture, singbox) = explicitPairFixture(mode, ProbeResult.Failure("upstream unavailable"))
            fixture.coordinator.run()
            assertEquals(1, singbox.probeCalls)
            assertEquals(1, singbox.stopCalls)
            assertTrue(fixture.sessionRecorder.startedEngines.isEmpty())
            assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
            verify(exactly = 0) { fixture.engineWatchdog.startRoutedProbeWatchdog(any(), any()) }
        }
    }
}
