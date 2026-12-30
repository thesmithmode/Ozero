package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.EngineStats
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.TunSpec
import ru.ozero.enginescore.Upstream
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceVpnStartupTest : StartSequenceFixture() {

    @Test
    fun `manual TUN success starts native tunnel, watchdogs, stats logger and session`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2091, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
                customDnsServers = listOf("1.1.1.1"),
            ),
        )
        val tunFd = fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(listOf(false), fixture.killswitchValues)
        verify(exactly = 1) {
            fixture.tunnelGateway.start(
                match { it.tunPfd === tunFd && it.socksPort == 2091 && it.socksAddress == "127.0.0.1" },
            )
        }
        assertEquals(tunFd, fixture.state.tunFdRef.get())
        assertEquals(listOf("BYEDPI"), fixture.sessionRecorder.startedEngines)
        coVerify(exactly = 1) { fixture.healthMonitor.start(2091) }
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.engineWatchdog.startStagnationWatchdog(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.statsLogger.start() }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `manual TUN establish null stops chain and requests service stop`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2092, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        fixture.establishedTunFd(fd = null)

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertEquals(true, fixture.stopRequested.get())
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN gateway nonzero code stops chain and reports engine failure`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2093, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns -7

        fixture.coordinator.run()

        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, "tunnel code=-7") }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN gateway throw stops chain and reports engine failure`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2094, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } throws IllegalStateException("native down")

        fixture.coordinator.run()

        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.contains("native down") },
            )
        }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `custom TUN attach failure closes descriptors stops chain and reports engine failure`() = runTest {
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
            override fun buildManualConfig(settings: SettingsModel?): EngineConfig =
                EngineConfig.WarpProxy(10000)
            override suspend fun attachTun(tunFd: Int): TunAttachResult =
                TunAttachResult.Failure("bad fd")
        }
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.WARP),
        )
        val dupFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { detachFd() } returns 123
        }
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 100
            every { dup() } returns dupFd
        }
        val builder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } returns tunFd
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "attachTun: bad fd")
        }
        verify(exactly = 1) { tunFd.close() }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN chain failure reports engine failure before establishing TUN`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            startResult = StartResult.Failure("manual failed"),
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, "manual failed") }
        verify(exactly = 0) { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN awaitReady timeout stops chain after native tunnel start`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2096,
            readyResult = EnginePlugin.ReadyResult.Timeout("not ready"),
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { fixture.tunnelGateway.stop() }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.startsWith("awaitReady fail") },
            )
        }
        coVerify(exactly = 0) { fixture.healthMonitor.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN establish null stops started chain and requests stop`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2098, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        fixture.establishedTunFd(null)

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertTrue(fixture.stopRequested.get())
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.startsWith("establishTun fail") },
            )
        }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN establish throw stops started chain and reports failure`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2099, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws IllegalStateException("vpn busy")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.startsWith("establishTun fail") },
            )
        }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual TUN native tunnel throw stops chain and reports failure`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2100, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } throws IllegalStateException("hev boom")

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                "tunnel threw: hev boom",
            )
        }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `custom TUN attach throw closes TUN and stops chain`() = runTest {
        val engine = ThrowingTunEngine(id = EngineId.BYEDPI, socksPort = 2102)
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2102
        }
        val dupFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { detachFd() } returns 2103
        }
        every { tunFd.dup() } returns dupFd
        val builder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } returns tunFd
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder
        fixture.establishedTunFd(tunFd)

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) { tunFd.close() }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                "attachTun threw: aidl dead",
            )
        }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `chain timeout reports the engine and never opens a tunnel`() = runTest {
        val engine = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            onStart = { kotlinx.coroutines.awaitCancellation() },
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = engine.id),
        )

        fixture.coordinator.run()

        assertTrue(fixture.stopRequested.get())
        assertIs<TunnelState.Failed>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(engine.id, "timeout") }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }
}
