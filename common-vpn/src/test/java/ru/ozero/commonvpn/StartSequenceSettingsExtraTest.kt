package ru.ozero.commonvpn

import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceSettingsExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `settings timeout aborts auto tun startup`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2133,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(),
            settingsFlow = stalledStartupSettings(),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(emptyList(), fixture.killswitchValues)
        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `settings timeout with no plugins requests stop before engine selection`() = runTest {
        val fixture = startFixture(
            settings = SettingsModel(),
            settingsFlow = stalledStartupSettings(),
        )

        fixture.coordinator.run()

        assertEquals(emptyList(), fixture.killswitchValues)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
    }

    @Test
    fun `settings timeout cannot select a default priority plugin`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2160,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(),
            settingsFlow = stalledStartupSettings(),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        assertEquals(emptyList(), fixture.killswitchValues)
        assertTrue(fixture.stopRequested.get())
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `allowlist failure aborts before starting engine`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2121,
            capabilities = tunnelCapabilities(),
        )
        val splitRules = FailingSplitTunnelRulesProvider()
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                splitMode = SplitTunnelMode.ALLOWLIST,
            ),
            splitTunnelRulesProvider = splitRules,
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, splitRules.allowlistReads)
        assertEquals(0, splitRules.blocklistReads)
        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
    }

    @Test
    fun `blocklist failure aborts before starting engine`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2122,
            capabilities = tunnelCapabilities(),
        )
        val splitRules = FailingSplitTunnelRulesProvider()
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                splitMode = SplitTunnelMode.BLOCKLIST,
            ),
            splitTunnelRulesProvider = splitRules,
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(0, splitRules.allowlistReads)
        assertEquals(1, splitRules.blocklistReads)
        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
    }

    @Test
    fun `custom tun applies ipv6 capable spec when settings enable ipv6`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            tunSpec = TunSpec(
                sessionName = "warp-v6",
                mtu = 1280,
                blocking = true,
                ipv4Address = "10.0.0.2",
                ipv4PrefixLength = 32,
                dnsServers = listOf("1.1.1.1"),
                allowFamilyV6 = true,
                ipv6Address = "fd00::2",
                ipv6PrefixLength = 128,
                routeAllV6 = true,
                routeCidrsV6 = listOf("fd00::/8"),
            ),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
                ipv6Enabled = true,
            ),
        )
        val tunFd = mockTunFd(rawFd = 63, dupFd = 630)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), true) } returns mockTunBuilder(tunFd)

        fixture.coordinator.run()

        assertEquals(tunFd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.tunBuilderHelper.applyEngineTunSpec(any(), true) }
    }

    @Test
    fun `tun mode passes custom dns and ipv6 flags to regular tun builder`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2162,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                ipv6Enabled = true,
                customDnsServers = listOf("9.9.9.9", "1.1.1.1"),
            ),
        )
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 64
        }
        val builder = mockTunBuilder(tunFd)
        every {
            fixture.tunBuilderHelper.buildTunBuilder(any(), true, listOf("9.9.9.9", "1.1.1.1"))
        } returns builder
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(tunFd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }
}
