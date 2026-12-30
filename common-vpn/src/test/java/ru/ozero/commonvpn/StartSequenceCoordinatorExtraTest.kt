package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Suppress("LargeClass")
class StartSequenceCoordinatorExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `routing policy requires a singbox bridge for another proxy engine`() = runTest {
        val source = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2200,
            capabilities = standaloneProxyCapabilities(),
        )
        val bridge = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 2201,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(
            source,
            bridge,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.BYEDPI,
                routingConfigJson = "policy",
                ipv6Enabled = false,
                customDnsServers = listOf("1.1.1.1"),
            ),
        )

        fixture.coordinator.run()

        val config = assertIs<EngineConfig.Singbox>(bridge.startedConfigs.single())
        assertEquals("policy", config.routingConfigJson)
        assertTrue(config.localSocksBridge)
        assertTrue(config.proxyMode)
        assertFalse(config.ipv6Enabled)
        assertEquals(listOf("1.1.1.1"), config.dnsServers)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `routing policy without a bridge never starts the source engine`() = runTest {
        val source = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            source,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.BYEDPI,
                routingConfigJson = "policy",
            ),
        )

        fixture.coordinator.run()

        assertTrue(source.startedConfigs.isEmpty())
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `routing bridge readiness failure rolls back both engines`() = runTest {
        val source = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2200,
            capabilities = standaloneProxyCapabilities(),
        )
        val bridge = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 2201,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
            readyResult = EnginePlugin.ReadyResult.Timeout("bridge unavailable"),
        )
        val fixture = startFixture(
            source,
            bridge,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.BYEDPI,
                routingConfigJson = "policy",
            ),
        )

        fixture.coordinator.run()

        assertEquals(1, source.stopCalls)
        assertEquals(1, bridge.stopCalls)
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `routing policy rejects a tunnel only source even when bridge exists`() = runTest {
        val source = FakeEnginePlugin(id = EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val bridge = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(
            source,
            bridge,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                routingConfigJson = "policy",
            ),
        )

        fixture.coordinator.run()

        assertTrue(source.startedConfigs.isEmpty())
        assertTrue(bridge.startedConfigs.isEmpty())
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `routing policy in tun mode establishes tunnel and watches the bridge`() = runTest {
        val source = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2200,
            capabilities = standaloneProxyCapabilities(),
        )
        val bridge = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            socksPort = 2201,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        val fixture = startFixture(
            source,
            bridge,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                routingConfigJson = "policy",
                killswitchEnabled = false,
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        val config = assertIs<EngineConfig.Singbox>(bridge.startedConfigs.single())
        assertTrue(config.localSocksBridge)
        assertFalse(config.proxyMode)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify { fixture.engineWatchdog.startRoutedProbeWatchdog(EngineId.BYEDPI, EngineId.SINGBOX) }
    }

    @Test
    fun `singbox applies routing without starting a second bridge`() = runTest {
        for (mode in listOf(TrafficMode.PROXY, TrafficMode.TUN)) {
            val engine = FakeEnginePlugin(
                id = EngineId.SINGBOX,
                socksPort = 2201,
                capabilities = standaloneProxyCapabilities(),
            )
            val fixture = startFixture(
                engine,
                settings = SettingsModel(
                    trafficMode = mode,
                    manualEngine = EngineId.SINGBOX,
                    routingConfigJson = "policy",
                    killswitchEnabled = false,
                ),
            )
            if (mode == TrafficMode.TUN) {
                fixture.establishedTunFd()
                every { fixture.tunnelGateway.start(any()) } returns 0
            }

            fixture.coordinator.run()

            val config = assertIs<EngineConfig.Singbox>(engine.startedConfigs.single())
            assertFalse(config.localSocksBridge)
            assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
            verify(exactly = if (mode == TrafficMode.TUN) 1 else 0) { fixture.tunnelGateway.start(any()) }
        }
    }

    @Test
    fun `tun routing readiness failure stops HEV and both engines`() = runTest {
        for (sourceFails in listOf(true, false)) {
            val source = FakeEnginePlugin(
                id = EngineId.BYEDPI,
                socksPort = 2200,
                capabilities = standaloneProxyCapabilities(),
                readyResult = if (sourceFails) {
                    EnginePlugin.ReadyResult.Timeout("source")
                } else {
                    EnginePlugin.ReadyResult.Ready
                },
            )
            val bridge = FakeEnginePlugin(
                id = EngineId.SINGBOX,
                socksPort = 2201,
                capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
                readyResult = EnginePlugin.ReadyResult.Timeout("bridge"),
            )
            val fixture = startFixture(
                source,
                bridge,
                settings = SettingsModel(
                    trafficMode = TrafficMode.TUN,
                    manualEngine = EngineId.BYEDPI,
                    routingConfigJson = "policy",
                    killswitchEnabled = false,
                ),
            )
            fixture.establishedTunFd()
            every { fixture.tunnelGateway.start(any()) } returns 0

            fixture.coordinator.run()

            verify(exactly = 1) { fixture.tunnelGateway.stop() }
            assertEquals(1, source.stopCalls)
            assertEquals(1, bridge.stopCalls)
            assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
            assertTrue(fixture.stopRequested.get())
        }
    }
}
