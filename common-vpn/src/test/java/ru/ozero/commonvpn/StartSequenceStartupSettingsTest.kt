package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EnginePreflight
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceStartupSettingsTest : StartSequenceFixture() {

    @Test
    fun `auto preflight rejects failed candidate and starts accepted candidate only`() = runTest {
        val rejected = FakeEnginePlugin(
            id = EngineId.WARP,
            preflightResult = EnginePreflight.Result.Fail("offline"),
            capabilities = standaloneProxyCapabilities(),
        )
        val accepted = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            preflightResult = EnginePreflight.Result.Ok,
            socksPort = 2110,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            rejected,
            accepted,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.SINGBOX),
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, rejected.startedConfigs.size)
        assertEquals(1, accepted.startedConfigs.size)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto preflight rejects all candidates and requests service stop`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.WARP,
            preflightResult = EnginePreflight.Result.Fail("offline"),
            capabilities = standaloneProxyCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.SINGBOX,
            preflightResult = EnginePreflight.Result.Fail("blocked"),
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

        assertEquals(0, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
        assertEquals(true, fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.WARP,
                match { it.contains("no engine reachable") },
            )
        }
    }

    @Test
    fun `killswitch no reachable engine keeps startup lockdown active`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            preflightResult = EnginePreflight.Result.Fail("blocked"),
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = emptyList(),
                killswitchEnabled = true,
            ),
        )
        val startupFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val startupBuilder = mockk<VpnService.Builder> {
            every { establish() } returns startupFd
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns startupBuilder
        every { fixture.engineWatchdog.handleEngineFailure(any(), any()) } answers {
            fixture.tunnelController.onKillswitchEngaged(firstArg(), secondArg())
            true
        }

        fixture.coordinator.run()

        assertTrue(fixture.tunnelController.killswitchActive.value)
        assertFalse(fixture.stopRequested.get())
        assertEquals(startupFd, fixture.state.lockdownStartupFdRef.get())
        verify(exactly = 0) { startupFd.close() }
    }

    @Test
    fun `custom tun establish throw keeps startup lockdown and avoids stopVpnRequest`() = runTest {
        val engine = object : EnginePlugin, TunFdAcceptor {
            override val id = EngineId.WARP
            override val capabilities = tunnelCapabilities()
            override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult =
                StartResult.Success(10000)
            override suspend fun stop() = Unit
            override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
            override fun stats(): Flow<EngineStats> = emptyFlow()
            override suspend fun tunSpec(): TunSpec? = TunSpec(
                sessionName = "test",
                mtu = 1400,
                blocking = true,
                ipv4Address = "10.0.0.2",
                ipv4PrefixLength = 32,
                dnsServers = listOf("1.1.1.1"),
            )
            override fun buildManualConfig(settings: SettingsModel?): EngineConfig {
                return EngineConfig.WarpProxy(socksPort = 10000)
            }
            override suspend fun attachTun(tunFd: Int): TunAttachResult = TunAttachResult.Success
        }

        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
                killswitchEnabled = true,
            ),
        )
        val startupFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val startupBuilder = mockk<VpnService.Builder> {
            every { establish() } returns startupFd
        }
        val engineBuilder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } throws IllegalStateException("slot busy")
        }

        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns startupBuilder
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns engineBuilder
        every { fixture.engineWatchdog.handleEngineFailure(any(), any()) } answers {
            fixture.tunnelController.onKillswitchEngaged(firstArg(), secondArg())
            true
        }

        fixture.coordinator.run()

        assertTrue(fixture.tunnelController.killswitchActive.value)
        assertFalse(fixture.stopRequested.get())
        assertEquals(startupFd, fixture.state.lockdownStartupFdRef.get())
        assertFalse(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.WARP,
                match { it.startsWith("VPN slot") },
            )
        }
        verify(exactly = 0) { startupFd.close() }
    }

    @Test
    fun `settings read timeout aborts without starting a default candidate`() = runTest {
        val defaultEngine = SettingsModel.DEFAULT_ENGINE_AUTO_PRIORITY.first()
        val engine = FakeEnginePlugin(id = defaultEngine, socksPort = 2098, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = defaultEngine),
            settingsFlow = stalledStartupSettings(),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        val job = backgroundScope.launch { fixture.coordinator.run() }
        advanceTimeBy(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS)
        advanceUntilIdle()
        job.join()

        assertEquals(1, fixture.settingsRepository.reads)
        assertEquals(0, engine.startedConfigs.size)
        assertEquals(emptyList(), fixture.killswitchValues)
        assertTrue(fixture.stopRequested.get())
        assertIs<TunnelState.Idle>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `allowlist split mode reads allowlist packages and passes them to the TUN builder`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2099, capabilities = tunnelCapabilities())
        val splitRules = StaticSplitTunnelRulesProvider(
            allowlist = setOf("com.example.browser", "com.example.app"),
            blocklist = setOf("com.example.blocked"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                splitMode = SplitTunnelMode.ALLOWLIST,
            ),
            splitTunnelRulesProvider = splitRules,
        )
        val tunFd = fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, splitRules.allowlistReads)
        assertEquals(0, splitRules.blocklistReads)
        // Initial snapshot plus the post-start selection check.
        assertEquals(2, fixture.settingsRepository.reads)
        verify(exactly = 1) {
            fixture.tunBuilderHelper.buildTunBuilder(
                match {
                    it.mode == SplitTunnelMode.ALLOWLIST &&
                        it.allowlist == setOf("com.example.browser", "com.example.app") &&
                        it.blocklist.isEmpty()
                },
                false,
                emptyList(),
            )
        }
        verify(exactly = 1) { fixture.tunnelGateway.start(match { it.tunPfd === tunFd && it.socksPort == 2099 }) }
        assertEquals(1, engine.startedConfigs.size)
    }

    @Test
    fun `allowlist split mode timeout aborts startup`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2100, capabilities = tunnelCapabilities())
        val splitRules = DelayedSplitTunnelRulesProvider(
            allowlist = setOf("com.example.browser"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                splitMode = SplitTunnelMode.ALLOWLIST,
            ),
            splitTunnelRulesProvider = splitRules,
        )
        val job = backgroundScope.launch { fixture.coordinator.run() }
        advanceTimeBy(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS)
        advanceUntilIdle()
        job.join()

        assertEquals(1, splitRules.allowlistReads)
        assertEquals(0, splitRules.blocklistReads)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `blocklist split mode reads blocklist packages and passes them to the TUN builder`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2101, capabilities = tunnelCapabilities())
        val splitRules = StaticSplitTunnelRulesProvider(
            allowlist = setOf("com.example.allowed"),
            blocklist = setOf("com.example.blocked", "com.example.blocked2"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                splitMode = SplitTunnelMode.BLOCKLIST,
            ),
            splitTunnelRulesProvider = splitRules,
        )
        val tunFd = fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(0, splitRules.allowlistReads)
        assertEquals(1, splitRules.blocklistReads)
        // Initial snapshot plus the post-start selection check.
        assertEquals(2, fixture.settingsRepository.reads)
        verify(exactly = 1) {
            fixture.tunBuilderHelper.buildTunBuilder(
                match {
                    it.mode == SplitTunnelMode.BLOCKLIST &&
                        it.allowlist.isEmpty() &&
                        it.blocklist == setOf("com.example.blocked", "com.example.blocked2")
                },
                false,
                emptyList(),
            )
        }
        verify(exactly = 1) { fixture.tunnelGateway.start(match { it.tunPfd === tunFd && it.socksPort == 2101 }) }
        assertEquals(1, engine.startedConfigs.size)
    }

    @Test
    fun `blocklist split mode timeout aborts startup`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2102, capabilities = tunnelCapabilities())
        val splitRules = DelayedSplitTunnelRulesProvider(
            blocklist = setOf("com.example.blocked"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                splitMode = SplitTunnelMode.BLOCKLIST,
            ),
            splitTunnelRulesProvider = splitRules,
        )
        val job = backgroundScope.launch { fixture.coordinator.run() }
        advanceTimeBy(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS)
        advanceUntilIdle()
        job.join()

        assertEquals(0, splitRules.allowlistReads)
        assertEquals(1, splitRules.blocklistReads)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
    }

    @Test
    fun `killswitch startup TUN is established before engine selection and retained with final TUN`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2095, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                killswitchEnabled = true,
            ),
        )
        val startupFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val finalFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2095
        }
        val startupBuilder = mockk<VpnService.Builder> {
            every { establish() } returns startupFd
        }
        val finalBuilder = mockk<VpnService.Builder> {
            every { establish() } returns finalFd
        }
        var buildCalls = 0
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } answers {
            if (buildCalls++ == 0) startupBuilder else finalBuilder
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } answers {
            if (buildCalls++ == 0) startupBuilder else finalBuilder
        }
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(listOf(true), fixture.killswitchValues)
        verify(exactly = 1) { startupFd.close() }
        assertEquals(null, fixture.state.lockdownStartupFdRef.get())
        assertEquals(finalFd, fixture.state.tunFdRef.get())
        verify(exactly = 1) { fixture.tunnelGateway.start(match { it.tunPfd === finalFd && it.socksPort == 2095 }) }
    }
}
