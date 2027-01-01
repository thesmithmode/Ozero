package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceNativeTunExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `auto tun native tunnel code failure retries next candidate without terminal failure`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2140,
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2141,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 54
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 55
        }
        val firstBuilder = mockk<VpnService.Builder> {
            every { establish() } returns firstFd
        }
        val secondBuilder = mockk<VpnService.Builder> {
            every { establish() } returns secondFd
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returnsMany
            listOf(firstBuilder, secondBuilder)
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns firstBuilder
        every { fixture.tunnelGateway.start(any()) } returnsMany listOf(7, 0)

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `manual tun native tunnel nonzero code stops chain and reports failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2123,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 9

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, "tunnel code=9")
        }
        verify(exactly = 0) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual tun establish null stops chain and reports vpn slot failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2125,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        fixture.establishedTunFd(fd = null)

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                match { it.contains("establishTun fail") },
            )
        }
    }

    @Test
    fun `manual tun establish throw requests stop before native tunnel start`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2126,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws IllegalStateException("vpn busy")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
    }

    @Test
    fun `manual tun closes fd and stops chain when stopping flips after establish`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2136,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 51
        }
        val builder = mockk<VpnService.Builder> {
            every { establish() } answers {
                fixture.state.stopping.set(true)
                tunFd
            }
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        verify(exactly = 1) { tunFd.close() }
        assertEquals(1, engine.stopCalls)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
    }

    @Test
    fun `manual tun native tunnel exception stops chain and reports failure`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2137,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } throws IllegalStateException("hev down")

        fixture.coordinator.run()

        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.BYEDPI,
                "tunnel threw: hev down",
            )
        }
    }

    @Test
    fun `manual tun success tolerates health monitor and session recorder failures`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2127,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
            sessionStatsRecorder = FailingSessionStatsRecorder(),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        coEvery { fixture.healthMonitor.start(any()) } throws IllegalStateException("health down")

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertEquals(null, fixture.state.elapsedAnchorRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.engineWatchdog.startStagnationWatchdog(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual tun health monitor cancellation is rethrown`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2150,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        coEvery { fixture.healthMonitor.start(any()) } throws CancellationException("cancel tun health")

        assertFailsWith<CancellationException> {
            fixture.coordinator.run()
        }

        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `manual tun regular establish throw requests stop before chain start`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2152,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws IllegalStateException("vpn slot busy")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returns builder

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        assertEquals(null, fixture.state.tunFdRef.get())
    }

    @Test
    fun `manual tun regular establish null requests stop and stops started chain`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2161,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returns mockTunBuilder(null)

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertTrue(fixture.stopRequested.get())
        assertEquals(null, fixture.state.tunFdRef.get())
    }

    @Test
    fun `manual tun success records session id and starts all non custom watchers`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2153,
            capabilities = tunnelCapabilities(),
        )
        val recorder = RecordingSessionStatsRecorder()
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
            sessionStatsRecorder = recorder,
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(listOf("BYEDPI"), recorder.startedEngines)
        assertEquals(1L, fixture.state.sessionIdRef.get())
        assertEquals(
            SessionElapsedAnchor(1L, requireNotNull(fixture.tunnelController.connectedSession.value).elapsedStartMs),
            fixture.state.elapsedAnchorRef.get(),
        )
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.BYEDPI) }
        verify(exactly = 0) { fixture.engineWatchdog.startPeerWatchdog(any()) }
        verify(exactly = 1) { fixture.engineWatchdog.startStagnationWatchdog(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `manual tun health monitor throws but non custom watchers and stats still start`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2169,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.BYEDPI,
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        coEvery { fixture.healthMonitor.start(any()) } throws IllegalStateException("health down")

        fixture.coordinator.run()

        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.BYEDPI) }
        verify(exactly = 0) { fixture.engineWatchdog.startPeerWatchdog(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.engineWatchdog.startStagnationWatchdog(EngineId.BYEDPI) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `auto tun first candidate native code failure resets and final tunnel code failure notifies`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2170,
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.FPTN,
            socksPort = 2171,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.FPTN),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 70
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 71
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), false, emptyList()) } returnsMany
            listOf(mockTunBuilder(firstFd), mockTunBuilder(secondFd))
        var starts = 0
        every { fixture.tunnelGateway.start(any()) } answers {
            starts++
            if (starts == 1) 9 else 8
        }

        fixture.coordinator.run()

        assertEquals(1, first.stopCalls)
        assertEquals(1, second.stopCalls)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.FPTN, "tunnel code=8") }
    }
}
