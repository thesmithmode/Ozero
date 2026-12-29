package ru.ozero.commonvpn

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceChainSafetyTest : StartSequenceFixture() {
    @Test
    fun `explicit pair rejects upstream without standalone SOCKS capability`() = runTest {
        val upstream = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities(false))
        val singbox = FakeEnginePlugin(
            EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(upstream, singbox, settings = pairSettings())

        fixture.coordinator.run()

        assertTrue(upstream.startedConfigs.isEmpty())
        assertTrue(singbox.startedConfigs.isEmpty())
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(singbox.id, "chain unavailable") }
    }

    @Test
    fun `explicit pair rejects singbox without upstream support`() = runTest {
        val upstream = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val singbox = FakeEnginePlugin(EngineId.SINGBOX, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(upstream, singbox, settings = pairSettings())

        fixture.coordinator.run()

        assertTrue(upstream.startedConfigs.isEmpty())
        assertTrue(singbox.startedConfigs.isEmpty())
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(singbox.id, "chain unavailable") }
    }

    @Test
    fun `explicit pair rejects missing upstream configuration before starting either engine`() = runTest {
        val upstream = mockk<EnginePlugin>()
        every { upstream.id } returns EngineId.BYEDPI
        every { upstream.capabilities } returns standaloneProxyCapabilities()
        coEvery { upstream.buildProxyConfigAwaitingStorage(any()) } returns null
        val singbox = FakeEnginePlugin(
            EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(upstream, singbox, settings = pairSettings())

        fixture.coordinator.run()

        assertTrue(singbox.startedConfigs.isEmpty())
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(singbox.id, "chain configuration unavailable")
        }
    }

    @Test
    fun `explicit pair rejects singbox configuration with incompatible routing`() = runTest {
        val upstream = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val singbox = mockk<EnginePlugin>()
        every { singbox.id } returns EngineId.SINGBOX
        every { singbox.capabilities } returns standaloneProxyCapabilities().copy(supportsUpstreamSocks = true)
        coEvery { singbox.buildProxyConfigAwaitingStorage(any()) } returns EngineConfig.Singbox(
            beanBlob = byteArrayOf(1), protocolType = 1, proxyMode = true, routingConfigJson = "policy",
        )
        val fixture = startFixture(upstream, singbox, settings = pairSettings())

        fixture.coordinator.run()

        assertTrue(upstream.startedConfigs.isEmpty())
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.SINGBOX, "chain unavailable") }
    }

    @Test
    fun `explicit pair rejects internal chains before either engine starts in both traffic modes`() = runTest {
        for (mode in listOf(TrafficMode.TUN, TrafficMode.PROXY)) {
            for (missing in listOf(false, true)) {
                val upstream = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
                val singbox = mockk<EnginePlugin>(relaxed = true)
                every { singbox.id } returns EngineId.SINGBOX
                every { singbox.capabilities } returns standaloneProxyCapabilities().copy(supportsUpstreamSocks = true)
                coEvery { singbox.buildProxyConfigAwaitingStorage(any()) } returns EngineConfig.Singbox(
                    beanBlob = byteArrayOf(1), protocolType = 1, proxyMode = true,
                    chainBeanBlobs = if (missing) emptyList() else listOf(byteArrayOf(2)),
                    chainProfileIds = listOf(2L),
                    missingChainProfileIds = if (missing) setOf(2L) else emptySet(),
                )
                val fixture = startFixture(upstream, singbox, settings = pairSettings().copy(trafficMode = mode))

                fixture.coordinator.run()

                assertTrue(upstream.startedConfigs.isEmpty())
                coVerify(exactly = 0) { singbox.start(any(), any()) }
                assertTrue(fixture.stopRequested.get())
                verify(exactly = 1) {
                    fixture.engineWatchdog.handleEngineFailure(EngineId.SINGBOX, "chain unavailable")
                }
            }
        }
    }

    @Test
    fun `explicit proxy pair rolls back both engines when upstream is not ready`() = runTest {
        val upstream = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("upstream unavailable"),
        )
        val singbox = FakeEnginePlugin(
            EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(upstream, singbox, settings = pairSettings())

        fixture.coordinator.run()

        assertEquals(1, upstream.stopCalls)
        assertEquals(1, singbox.stopCalls)
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(singbox.id, "upstream awaitReady fail") }
    }

    @Test
    fun `explicit tunnel pair rolls back when upstream readiness fails`() = runTest {
        val upstream = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("upstream unavailable"),
        )
        val singbox = FakeEnginePlugin(
            EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(upstream, singbox, settings = pairSettings().copy(trafficMode = TrafficMode.TUN))
        fixture.establishedTunFd()

        fixture.coordinator.run()

        assertEquals(1, upstream.stopCalls)
        assertEquals(1, singbox.stopCalls)
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `manual engine change during successful startup rejects the old connection`() = runTest {
        val initial = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.BYEDPI)
        val settings = MutableStateFlow(initial)
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStart = { settings.value = initial.copy(manualEngine = EngineId.WARP) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(first, second, settings = initial, settingsFlow = settings, network = { 1 })

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertTrue(second.startedConfigs.isEmpty())
        assertIs<TunnelState.Failed>(fixture.tunnelController.state.value)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "connection changed during startup")
        }
    }

    private fun pairSettings() = SettingsModel(
        trafficMode = TrafficMode.PROXY,
        manualEngine = EngineId.SINGBOX,
        singboxUseByeDpiUpstream = true,
    )
}
