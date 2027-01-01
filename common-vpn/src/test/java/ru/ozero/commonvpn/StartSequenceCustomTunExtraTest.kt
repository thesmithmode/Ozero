package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartSequenceCustomTunExtraTest : StartSequenceExtraFixture() {

    @Test
    fun `custom tun establish null with handled watchdog does not request service stop`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
            failureHandled = true,
        )
        val builder = mockTunBuilder(fd = null)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(0, engine.attachCalls)
        assertFalse(fixture.stopRequested.get())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.WARP,
                match { it.contains("VPN slot") },
            )
        }
    }

    @Test
    fun `custom tun without tun spec returns without starting chain`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            tunSpec = null,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        assertEquals(0, engine.attachCalls)
        assertFalse(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `custom tun establish throw with unhandled watchdog requests service stop`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
            failureHandled = false,
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws IllegalStateException("slot busy")
        }
        every { builder.addRoute(any<String>(), any()) } returns builder
        every { builder.addDisallowedApplication(any()) } returns builder
        every { builder.addAllowedApplication(any()) } returns builder
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertTrue(fixture.stopRequested.get())
        assertEquals(0, engine.startedConfigs.size)
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.WARP,
                match { it.contains("VPN slot") },
            )
        }
    }

    @Test
    fun `custom tun chain failure after establish does not attach tun`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            startResult = StartResult.Failure("custom chain failed"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tun = mockTunFd(rawFd = 47, dupFd = 48)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns mockTunBuilder(fd = tun)

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(0, engine.attachCalls)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "custom chain failed") }
    }

    @Test
    fun `custom tun attach throw closes duplicate and tun and reports failure`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            attachThrows = true,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tun = mockTunFd(rawFd = 53, dupFd = 54)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns mockTunBuilder(fd = tun)

        fixture.coordinator.run()

        assertEquals(listOf(54), engine.attachedFds)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { tun.close() }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.WARP,
                "attachTun threw: attach down",
            )
        }
    }

    @Test
    fun `custom tun attach failure closes tun stops chain and reports failure`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Failure("attach denied"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tun = mockTunFd(rawFd = 43, dupFd = 44)
        val builder = mockTunBuilder(fd = tun)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(listOf(44), engine.attachedFds)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { tun.close() }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "attachTun: attach denied")
        }
    }

    @Test
    fun `custom tun attach throw tolerates tun close failure and reports original failure`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            attachThrows = true,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tun = mockTunFd(rawFd = 75, dupFd = 175, closeThrows = true)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns mockTunBuilder(fd = tun)

        fixture.coordinator.run()

        assertEquals(listOf(175), engine.attachedFds)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { tun.close() }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(
                EngineId.WARP,
                "attachTun threw: attach down",
            )
        }
    }

    @Test
    fun `custom tun attach failure tolerates tun close failure and reports attach reason`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Failure("attach denied"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tun = mockTunFd(rawFd = 76, dupFd = 176, closeThrows = true)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns mockTunBuilder(fd = tun)

        fixture.coordinator.run()

        assertEquals(listOf(176), engine.attachedFds)
        assertEquals(1, engine.stopCalls)
        verify(exactly = 1) { tun.close() }
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "attachTun: attach denied")
        }
    }

    @Test
    fun `custom tun success starts peer and stagnation watchdogs without native gateway`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tun = mockTunFd(rawFd = 45, dupFd = 46)
        val builder = mockTunBuilder(fd = tun)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(listOf(46), engine.attachedFds)
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.engineWatchdog.startHealthKillswitchWatcher(any()) }
        verify(exactly = 1) { fixture.engineWatchdog.startPeerWatchdog(EngineId.WARP) }
        verify(exactly = 1) { fixture.engineWatchdog.startStagnationWatchdog(EngineId.WARP) }
    }

    @Test
    fun `custom tun establish null with unhandled watchdog requests stop`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
            failureHandled = false,
        )
        val builder = mockTunBuilder(null)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, any()) }
    }

    @Test
    fun `custom tun stopping after establish closes fd and skips chain start`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tunFd = mockTunFd(rawFd = 68, dupFd = 680)
        val lockdownFd = mockk<ParcelFileDescriptor>(relaxed = true)
        val builder = mockTunBuilder(tunFd)
        fixture.state.lockdownStartupFdRef.set(lockdownFd)
        every { builder.establish() } answers {
            fixture.state.stopping.set(true)
            tunFd
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(0, engine.startedConfigs.size)
        verify(exactly = 1) { lockdownFd.close() }
        verify(exactly = 1) { tunFd.close() }
        assertEquals(null, fixture.state.tunFdRef.get())
    }

    @Test
    fun `custom tun success records session and starts peer watchdog only`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val recorder = RecordingSessionStatsRecorder()
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
            sessionStatsRecorder = recorder,
        )
        val tunFd = mockTunFd(rawFd = 59, dupFd = 590)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns mockTunBuilder(tunFd)

        fixture.coordinator.run()

        assertEquals(listOf("WARP"), recorder.startedEngines)
        assertEquals(1L, fixture.state.sessionIdRef.get())
        assertEquals(
            SessionElapsedAnchor(1L, requireNotNull(fixture.tunnelController.connectedSession.value).elapsedStartMs),
            fixture.state.elapsedAnchorRef.get(),
        )
        coVerify(exactly = 0) { fixture.healthMonitor.start(any()) }
        verify(exactly = 0) { fixture.engineWatchdog.startHealthKillswitchWatcher(any()) }
        verify(exactly = 1) { fixture.engineWatchdog.startPeerWatchdog(EngineId.WARP) }
        verify(exactly = 1) { fixture.engineWatchdog.startStagnationWatchdog(EngineId.WARP) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `custom tun success tolerates session recorder failure`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
            sessionStatsRecorder = FailingSessionStatsRecorder(),
        )
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns
            mockTunBuilder(mockTunFd(rawFd = 60, dupFd = 600))

        fixture.coordinator.run()

        assertEquals(-1L, fixture.state.sessionIdRef.get())
        assertEquals(null, fixture.state.elapsedAnchorRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `custom tun start chain failure after tun skips attach and reports final failure`() = runTest {
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            startResult = StartResult.Failure("custom start failed"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tunFd = mockTunFd(rawFd = 74, dupFd = 174)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), false) } returns mockTunBuilder(tunFd)

        fixture.coordinator.run()

        assertEquals(0, engine.attachCalls)
        assertTrue(fixture.stopRequested.get())
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "custom start failed") }
    }

    @Test
    fun `custom tun stopping during attach closes owned tun and stops chain`() = runTest {
        lateinit var fixture: StartFixture
        val engine = FakeTunEnginePlugin(
            id = EngineId.WARP,
            attachResult = TunAttachResult.Success,
            onAttach = { fixture.state.stopping.set(true) },
        )
        fixture = startFixture(
            engine,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = EngineId.WARP,
            ),
        )
        val tunFd = mockTunFd(rawFd = 75, dupFd = 175)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), false) } returns mockTunBuilder(tunFd)

        fixture.coordinator.run()

        verify(exactly = 1) { tunFd.close() }
        assertEquals(1, engine.stopCalls)
        assertFalse(fixture.stopRequested.get())
    }
}
