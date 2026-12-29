package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineCapabilities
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
import ru.ozero.enginescore.settings.AppMode
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.HostsMode
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.SettingsRepository
import ru.ozero.enginescore.settings.SplitTunnelMode
import ru.ozero.enginescore.settings.TrafficMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Suppress("LargeClass", "TooManyFunctions")
class StartSequenceCoordinatorBehaviorTest : StartSequenceFixture() {

    @Test
    fun `live singbox binder death hands protected TUN to the next auto candidate once`() = runTest {
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("offline"),
        )
        val owner = CustomTunEngine(EngineId.SINGBOX, 0)
        val events = mutableListOf<String>()
        val live = object : EnginePlugin by owner, TunFdAcceptor by owner {
            override suspend fun stop() {
                events += "stop singbox"
            }
        }
        val next = FakeEnginePlugin(
            EngineId.WARP,
            capabilities = tunnelCapabilities(),
            onStart = { events += "start warp" },
        )
        val chain = ChainOrchestrator(setOf(first, live, next))
        val fixture = startFixture(
            first, live, next,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                killswitchEnabled = true,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, live.id, next.id),
            ),
            chainOrchestrator = chain,
            network = { 1 },
        )
        val startup = mockk<ParcelFileDescriptor>(relaxed = true)
        val original = mockk<ParcelFileDescriptor>(relaxed = true)
        val replacement = mockk<ParcelFileDescriptor>(relaxed = true)
        val duplicate = mockk<ParcelFileDescriptor>()
        every { original.dup() } returns duplicate
        every { original.close() } answers { events += "close old TUN" }
        every { duplicate.detachFd() } returns 3303
        val custom = customTunBuilder(original)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns custom
        val standard = mockk<VpnService.Builder>()
        var calls = 0
        every { standard.establish() } answers {
            if (++calls == 1) {
                startup
            } else {
                assertTrue(fixture.state.tunFdRef.get() === original)
                events += "establish new TUN"
                replacement
            }
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns standard
        every { fixture.tunnelGateway.start(any()) } returns 0
        val router = fixture.failureRouter(this, chain)

        fixture.coordinator.run()
        assertEquals(1, first.startedConfigs.size)
        assertEquals(listOf(3303), owner.attachedFds)
        assertEquals(live.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        repeat(2) { router.handleEngineFailure(live.id, "binder-died") }
        assertFalse(fixture.tunnelController.killswitchActive.value)
        assertTrue(next.startedConfigs.isEmpty())
        advanceUntilIdle()
        router.handleEngineFailure(live.id, "binder-died")
        advanceUntilIdle()

        assertEquals(next.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        assertEquals(listOf("stop singbox", "start warp", "establish new TUN", "close old TUN"), events)
        assertEquals(1, next.startedConfigs.size)
        assertFalse(fixture.stopRequested.get())
        assertTrue(fixture.state.tunFdRef.get() === replacement)
        verify(exactly = 1) { startup.close() }
        verify(exactly = 0) { replacement.close() }
    }

    @Test
    fun `singbox binder death cannot bypass manual selection or uncertain cleanup`() = runTest {
        for (manual in listOf(true, false)) {
            var cleanupAttempts = 0
            val live = FakeEnginePlugin(
                EngineId.SINGBOX,
                capabilities = standaloneProxyCapabilities(),
                onStop = {
                    cleanupAttempts++
                    error("unconfirmed stop")
                },
            )
            val next = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
            val chain = ChainOrchestrator(setOf(live, next))
            val fixture = startFixture(
                live, next,
                settings = SettingsModel(
                    trafficMode = TrafficMode.PROXY,
                    manualEngine = live.id.takeIf { manual },
                    engineAutoPriority = listOf(live.id, next.id),
                ),
                chainOrchestrator = chain,
                network = { 1 },
            )
            fixture.coordinator.run()
            assertEquals(live.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
            fixture.failureRouter(this, chain).handleEngineFailure(live.id, "binder-died")
            advanceUntilIdle()

            assertEquals(if (manual) 0 else 1, cleanupAttempts)
            assertTrue(next.startedConfigs.isEmpty())
            assertTrue(fixture.stopRequested.get())
            assertIs<TunnelState.Failed>(fixture.tunnelController.state.value)
        }
    }

    @Test
    fun `cancellation while establishing TUN does not retry`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        val builder = mockk<VpnService.Builder> {
            every { establish() } throws kotlinx.coroutines.CancellationException("cancelled")
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder

        assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.coordinator.run() }
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `cancellation while establishing custom TUN does not retry or report failure`() = runTest {
        val first = CustomTunEngine(EngineId.BYEDPI, 2102)
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        val builder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } throws kotlinx.coroutines.CancellationException("cancelled")
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.coordinator.run() }
        assertEquals(0, first.attachedFds.size)
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `cancellation while attaching TUN does not retry`() = runTest {
        val first = CustomTunEngine(EngineId.BYEDPI, 2102, onAttach = {
            throw kotlinx.coroutines.CancellationException("cancelled")
        })
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        val tun = mockk<ParcelFileDescriptor>(relaxed = true)
        val duplicate = mockk<ParcelFileDescriptor>(relaxed = true) { every { detachFd() } returns 2103 }
        every { tun.dup() } returns duplicate
        val builder = mockk<VpnService.Builder>(relaxed = true) { every { establish() } returns tun }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder
        fixture.establishedTunFd(tun)

        assertFailsWith<kotlinx.coroutines.CancellationException> { fixture.coordinator.run() }
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `changing automatic selection during cleanup prevents retry`() = runTest {
        val initial = SettingsModel(
            trafficMode = TrafficMode.PROXY,
            manualEngine = null,
            engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
        )
        val settings = MutableStateFlow(initial)
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            2080,
            capabilities = standaloneProxyCapabilities(),
            onStop = { settings.value = initial.copy(manualEngine = EngineId.BYEDPI) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, 2081, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(first, second, settings = initial, settingsFlow = settings, network = { 1 })
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        retry()
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `confirmed failure after connection tries the next auto engine once`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 2080, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, 2081, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { 1 },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        assertEquals(null, fixture.coordinator.claimConfirmedFailure(first.id))
        retry()
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
    }

    @Test
    fun `confirmed failure cannot retry after network changes or stop`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 2080, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, 2081, capabilities = standaloneProxyCapabilities())
        var network = 1
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { network },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        network = 2
        fixture.state.stopping.set(true)
        retry()
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `failed HEV cleanup prevents starting the next engine`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 2080, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, 2081, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { 1 },
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        every { fixture.tunnelGateway.stop() } throws IllegalStateException("stop failed")
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        retry()
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `failed HEV cleanup also blocks a later start in the same service`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 2080, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, 2081, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
            network = { 1 },
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        every { fixture.tunnelGateway.stop() } throws IllegalStateException("stop failed")
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        retry()

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `MASQUE proxy and VPN use routed watchdog`() = runTest {
        for (mode in listOf(TrafficMode.PROXY, TrafficMode.TUN)) {
            val engine = FakeEnginePlugin(
                id = EngineId.MASQUE,
                socksPort = 2088,
                capabilities = standaloneProxyCapabilities().copy(requiresRoutedProbe = true),
            )
            val fixture = startFixture(
                engine,
                settings = SettingsModel(
                    trafficMode = mode,
                    manualEngine = EngineId.MASQUE,
                    warpTransport = EngineId.MASQUE,
                ),
            )
            if (mode == TrafficMode.TUN) {
                fixture.establishedTunFd()
                every { fixture.tunnelGateway.start(any()) } returns 0
            }
            fixture.coordinator.run()
            assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
            verify(exactly = 1) { fixture.engineWatchdog.startRoutedProbeWatchdog(EngineId.MASQUE) }
            verify(exactly = 0) { fixture.engineWatchdog.startPeerWatchdog(any()) }
            verify(exactly = if (mode == TrafficMode.TUN) 1 else 0) { fixture.tunnelGateway.start(any()) }
        }
    }

    @Test
    fun `manual WARP starts saved MASQUE transport on the next connection`() = runTest {
        val engine = FakeEnginePlugin(EngineId.MASQUE, 2080, capabilities = standaloneProxyCapabilities())
        val saved = SettingsModel(
            trafficMode = TrafficMode.PROXY,
            manualEngine = EngineId.WARP,
            warpTransport = EngineId.MASQUE,
        )
        val fixture = startFixture(engine, settings = saved)
        fixture.coordinator.run()
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertEquals(listOf("MASQUE:PROXY"), fixture.sessionRecorder.startedEngines)
        assertEquals(EngineId.WARP, saved.manualEngine)
    }

    @Test
    fun `transport saved during connection is used after stop and next start`() = runTest {
        val warp = FakeEnginePlugin(EngineId.WARP, 2080, capabilities = standaloneProxyCapabilities())
        val masque = FakeEnginePlugin(EngineId.MASQUE, 2081, capabilities = standaloneProxyCapabilities())
        val initial = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.WARP)
        val settings = MutableStateFlow(initial)
        val first = startFixture(warp, masque, settings = initial, settingsFlow = settings)
        first.coordinator.run()
        assertEquals(EngineId.WARP, (first.tunnelController.state.value as TunnelState.Connected).engineId)

        settings.value = initial.copy(warpTransport = EngineId.MASQUE)
        assertEquals(EngineId.WARP, (first.tunnelController.state.value as TunnelState.Connected).engineId)
        first.tunnelController.onDisconnecting()
        first.tunnelController.reset()

        val next = startFixture(warp, masque, settings = initial, settingsFlow = settings)
        next.coordinator.run()
        assertEquals(EngineId.MASQUE, (next.tunnelController.state.value as TunnelState.Connected).engineId)
        assertEquals(EngineId.WARP, settings.value.manualEngine)
    }

    @Test
    fun `Opera proxy retains routed watchdog independently of capability flag`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.OPERA,
            socksPort = 2088,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.OPERA),
        )
        fixture.coordinator.run()
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.OPERA) }
        verify(exactly = 1) { fixture.engineWatchdog.startRoutedProbeWatchdog(EngineId.OPERA) }
        verify(exactly = 0) { fixture.engineWatchdog.startPeerWatchdog(any()) }
    }

    @Test
    fun `existing SOCKS engines retain health monitor without routed probe watchdog`() = runTest {
        val ids = EngineId.entries.filterNot {
            it == EngineId.MASQUE || it == EngineId.OPERA || it == EngineId.GFVPN
        }
        for (id in ids) {
            val engine = FakeEnginePlugin(
                id = id,
                socksPort = 2088,
                capabilities = standaloneProxyCapabilities(),
            )
            val fixture = startFixture(
                engine,
                settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = id),
            )
            fixture.coordinator.run()
            assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
            verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(id) }
            verify(exactly = 0) { fixture.engineWatchdog.startRoutedProbeWatchdog(any()) }
            verify(exactly = 0) { fixture.engineWatchdog.startPeerWatchdog(any()) }
        }
    }

    @Test
    fun `Singbox and Opera custom TUN retain routed watchdog and Warp retains peer watchdog`() = runTest {
        for (id in listOf(EngineId.SINGBOX, EngineId.OPERA, EngineId.WARP)) {
            val engine = CustomTunEngine(id = id, socksPort = 2088)
            val fixture = startFixture(
                engine,
                settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = id),
            )
            val dupFd = mockk<ParcelFileDescriptor>(relaxed = true) {
                every { detachFd() } returns 2205
            }
            val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
                every { fd } returns 2204
                every { dup() } returns dupFd
            }
            val builder = mockk<VpnService.Builder>(relaxed = true) {
                every { establish() } returns tunFd
            }
            every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder
            fixture.coordinator.run()
            assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
            assertEquals(listOf(2205), engine.attachedFds)
            verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
            verify(exactly = 0) { fixture.engineWatchdog.startHealthKillswitchWatcher(any()) }
            verify(exactly = if (id != EngineId.WARP) 1 else 0) {
                fixture.engineWatchdog.startRoutedProbeWatchdog(id)
            }
            verify(exactly = if (id == EngineId.WARP) 1 else 0) {
                fixture.engineWatchdog.startPeerWatchdog(id)
            }
        }
    }

    @Test
    fun `only an explicit start may resume after the active transport was retired`() = runTest {
        val saved = SettingsModel(
            trafficMode = TrafficMode.PROXY,
            manualEngine = EngineId.MASQUE, warpTransport = EngineId.MASQUE,
            engineConfirmationRequired = true,
        )
        val engine = FakeEnginePlugin(EngineId.MASQUE, 2080, capabilities = standaloneProxyCapabilities())
        val blocked = startFixture(engine, settings = saved)
        blocked.state.platformRequest.requireTunnel()
        blocked.coordinator.run()
        assertTrue(blocked.stopRequested.get())
        assertTrue(blocked.sessionRecorder.startedEngines.isEmpty())
        assertEquals(0, blocked.settingsRepository.confirmations)
        verify(exactly = 0) { blocked.tunnelGateway.start(any()) }

        val accepted = startFixture(engine, settings = saved)
        accepted.coordinator.run(explicit = true)
        assertEquals(1, accepted.settingsRepository.confirmations)
        assertIs<TunnelState.Connected>(accepted.tunnelController.state.value)
        assertEquals(listOf("MASQUE:PROXY"), accepted.sessionRecorder.startedEngines)
    }

    @Test
    fun `platform always-on with saved proxy uses the real TUN path not a local-only Connected event`() = runTest {
        val engine = FakeEnginePlugin(EngineId.MASQUE, 2080, capabilities = standaloneProxyCapabilities())
        val saved =
            SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = EngineId.MASQUE,
                warpTransport = EngineId.MASQUE,
            )
        val fixture = startFixture(engine, settings = saved)
        val fd = fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0
        assertFalse(fixture.state.platformRequest.requireTunnel())
        fixture.coordinator.run()
        assertEquals(TrafficMode.PROXY, saved.trafficMode)
        assertEquals(fd, fixture.state.tunFdRef.get())
        verify(exactly = 1) { fixture.tunnelGateway.start(match { it.tunPfd === fd }) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        assertEquals(listOf("MASQUE"), fixture.sessionRecorder.startedEngines)
    }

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
    fun `stopping state exits before settings or engine side effects`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.SINGBOX, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.SINGBOX),
            stopping = true,
        )

        fixture.coordinator.run()

        assertEquals(0, fixture.settingsRepository.reads)
        assertEquals(0, engine.startedConfigs.size)
        assertEquals(emptyList(), fixture.killswitchValues)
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
    fun `Opera proxy uses routed watchdog`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.OPERA,
            socksPort = 10813,
            capabilities = standaloneProxyCapabilities(),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = EngineId.OPERA),
        )

        fixture.coordinator.run()

        assertEquals(listOf<EngineConfig>(EngineConfig.Opera(proxyMode = true)), engine.startedConfigs)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 1) { fixture.engineWatchdog.startRoutedProbeWatchdog(EngineId.OPERA) }
        verify(exactly = 1) { fixture.engineWatchdog.startHealthKillswitchWatcher(EngineId.OPERA) }
        assertEquals(EngineId.OPERA, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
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
    fun `auto TUN retries next candidate after native tunnel candidate failure`() = runTest {
        val first = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2201, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(id = EngineId.WARP, socksPort = 2202, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2201
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2202
        }
        val firstBuilder = mockk<VpnService.Builder> {
            every { establish() } returns firstFd
        }
        val secondBuilder = mockk<VpnService.Builder> {
            every { establish() } returns secondFd
        }
        var buildCalls = 0
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } answers {
            if (buildCalls++ == 0) firstBuilder else secondBuilder
        }
        every { fixture.tunnelGateway.start(any()) } returnsMany listOf(-1, 0)

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        verify(exactly = 1) { firstFd.close() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
        verify(exactly = 1) { fixture.tunnelGateway.start(match { it.tunPfd === secondFd && it.socksPort == 2202 }) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto custom TUN skips candidate without spec and starts next candidate`() = runTest {
        val first = CustomTunEngine(id = EngineId.WARP, socksPort = 2203, tunSpec = null)
        val second = CustomTunEngine(id = EngineId.BYEDPI, socksPort = 2204)
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.WARP, EngineId.BYEDPI),
            ),
        )
        val dupFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { detachFd() } returns 2205
        }
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2204
            every { dup() } returns dupFd
        }
        val builder = mockk<VpnService.Builder>(relaxed = true) {
            every { establish() } returns tunFd
        }
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(0, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(listOf(2205), second.attachedFds)
        assertFalse(fixture.stopRequested.get())
        assertEquals(tunFd, fixture.state.tunFdRef.get())
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 1) { fixture.statsLogger.start() }
    }

    @Test
    fun `auto TUN cleanup stops failed candidate before starting next candidate`() = runTest {
        val events = mutableListOf<String>()
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2211,
            capabilities = tunnelCapabilities(),
            onStart = { events += "start BYEDPI" },
            onStop = { events += "stop BYEDPI" },
        )
        val second = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2212,
            capabilities = tunnelCapabilities(),
            onStart = { events += "start WARP" },
            onStop = { events += "stop WARP" },
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2211
            every { close() } answers {
                events += "close BYEDPI fd"
                Unit
            }
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2212
        }
        val firstBuilder = mockk<VpnService.Builder> {
            every { establish() } returns firstFd
        }
        val secondBuilder = mockk<VpnService.Builder> {
            every { establish() } returns secondFd
        }
        var buildCalls = 0
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } answers {
            if (buildCalls++ == 0) firstBuilder else secondBuilder
        }
        every { fixture.tunnelGateway.start(any()) } answers {
            events += "tunnel ${firstArg<HevTunnelConfig>().socksPort}"
            if (firstArg<HevTunnelConfig>().socksPort == 2211) -1 else 0
        }

        fixture.coordinator.run()

        assertEquals(
            listOf(
                "start BYEDPI",
                "tunnel 2211",
                "stop BYEDPI",
                "close BYEDPI fd",
                "start WARP",
                "tunnel 2212",
            ),
            events,
        )
        assertEquals(1, first.stopCalls)
        assertEquals(0, second.stopCalls)
        verify(exactly = 1) { firstFd.close() }
        verify(exactly = 0) { secondFd.close() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto readiness timeout retires HEV before retry and holds the blocking fd until replacement`() = runTest {
        val events = mutableListOf<String>()
        val masque = FakeEnginePlugin(
            EngineId.MASQUE, 2213, tunnelCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("not ready"),
            onStop = { events += "chain stopped" },
        )
        val warp = FakeEnginePlugin(
            EngineId.WARP, 2214, tunnelCapabilities(),
            onStart = { events += "next engine" },
        )
        val fixture = startFixture(
            masque, warp,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN, killswitchEnabled = true,
                engineAutoPriority = listOf(EngineId.MASQUE, EngineId.WARP), manualEngine = null,
            ),
        )
        val lockdown = mockk<ParcelFileDescriptor>(relaxed = true)
        val first = mockk<ParcelFileDescriptor>(relaxed = true)
        val second = mockk<ParcelFileDescriptor>(relaxed = true)
        val builder = mockk<VpnService.Builder>()
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
        every { builder.establish() } returnsMany listOf(lockdown, first, second)
        every { first.close() } answers { events += "first fd closed" }
        every { fixture.tunnelGateway.start(any()) } answers {
            events += "HEV " + firstArg<HevTunnelConfig>().socksPort
            0
        }
        every { fixture.tunnelGateway.stop() } answers { events += "HEV stopped" }

        fixture.coordinator.run()

        assertEquals(
            listOf("HEV 2213", "chain stopped", "HEV stopped", "next engine", "first fd closed", "HEV 2214"),
            events,
        )
        assertEquals(second, fixture.state.tunFdRef.get())
        verify(exactly = 0) { second.close() }
        assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
    }

    @Test
    fun `auto TUN reports runtime failure only for last candidate`() = runTest {
        val first = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            socksPort = 2221,
            capabilities = tunnelCapabilities(),
        )
        val second = FakeEnginePlugin(
            id = EngineId.WARP,
            socksPort = 2222,
            capabilities = tunnelCapabilities(),
        )
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
            ),
        )
        val firstFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2221
        }
        val secondFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2222
        }
        val firstBuilder = mockk<VpnService.Builder> {
            every { establish() } returns firstFd
        }
        val secondBuilder = mockk<VpnService.Builder> {
            every { establish() } returns secondFd
        }
        var buildCalls = 0
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } answers {
            if (buildCalls++ == 0) firstBuilder else secondBuilder
        }
        every { fixture.tunnelGateway.start(any()) } returns -1

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(1, second.stopCalls)
        verify(exactly = 1) {
            fixture.tunnelGateway.start(match { it.tunPfd === firstFd && it.socksPort == 2221 })
        }
        verify(exactly = 1) {
            fixture.tunnelGateway.start(match { it.tunPfd === secondFd && it.socksPort == 2222 })
        }
        verify(exactly = 1) { firstFd.close() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(EngineId.BYEDPI, any()) }
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(EngineId.WARP, "tunnel code=-1") }
        assertTrue(fixture.stopRequested.get())
        assertIs<TunnelState.Failed>(fixture.tunnelController.state.value)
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
    fun `manual TUN stopping after establish closes TUN and stops chain`() = runTest {
        val engine = FakeEnginePlugin(id = EngineId.BYEDPI, socksPort = 2097, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = EngineId.BYEDPI),
        )
        val tunFd = mockk<ParcelFileDescriptor>(relaxed = true) {
            every { fd } returns 2097
        }
        val builder = mockk<VpnService.Builder> {
            every { establish() } answers {
                fixture.state.stopping.set(true)
                tunFd
            }
        }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(1, engine.startedConfigs.size)
        assertEquals(1, engine.stopCalls)
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) { tunFd.close() }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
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

    @Test
    fun `stop during successful attachment closes the original descriptor and prevents connected state`() = runTest {
        lateinit var fixture: StartFixture
        val engine = CustomTunEngine(EngineId.WARP, 0, onAttach = {
            fixture.state.stopping.set(true)
            TunAttachResult.Success
        })
        fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = engine.id),
        )
        val original = mockk<ParcelFileDescriptor>(relaxed = true)
        val duplicate = mockk<ParcelFileDescriptor>()
        every { original.dup() } returns duplicate
        every { duplicate.detachFd() } returns 3302
        val builder = customTunBuilder(original)
        every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns builder

        fixture.coordinator.run()

        assertEquals(listOf(3302), engine.attachedFds)
        assertEquals(null, fixture.state.tunFdRef.get())
        verify(exactly = 1) { original.close() }
        verify(exactly = 0) { fixture.statsLogger.start() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        assertFalse(fixture.tunnelController.state.value is TunnelState.Connected)
    }

    @Test
    fun `automatic retry keeps failed custom tunnel blocking until replacement is established`() = runTest {
        for (throws in listOf(false, true)) {
            val first = CustomTunEngine(EngineId.WARP, 0, onAttach = {
                if (throws) error("attach lost")
                TunAttachResult.Failure("refused")
            })
            val second = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
            val fixture = startFixture(
                first,
                second,
                settings = SettingsModel(
                    trafficMode = TrafficMode.TUN,
                    killswitchEnabled = true,
                    manualEngine = null,
                    engineAutoPriority = listOf(first.id, second.id),
                ),
            )
            val startup = mockk<ParcelFileDescriptor>(relaxed = true)
            val original = mockk<ParcelFileDescriptor>(relaxed = true)
            val replacement = mockk<ParcelFileDescriptor>(relaxed = true)
            val duplicate = mockk<ParcelFileDescriptor>()
            every { original.dup() } returns duplicate
            every { duplicate.detachFd() } returns 3303
            val custom = customTunBuilder(original)
            every { fixture.tunBuilderHelper.applyEngineTunSpec(any(), any()) } returns custom
            val standard = mockk<VpnService.Builder>()
            var calls = 0
            every { standard.establish() } answers {
                if (++calls == 1) {
                    startup
                } else {
                    assertTrue(fixture.state.tunFdRef.get() === original)
                    replacement
                }
            }
            every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns standard
            every { fixture.tunnelGateway.start(any()) } returns 0

            fixture.coordinator.run()

            assertEquals(listOf(3303), first.attachedFds)
            assertEquals(2, calls)
            verify(exactly = 1) { startup.close() }
            verify(exactly = 1) { original.close() }
            verify(exactly = 0) { replacement.close() }
            verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
            assertTrue(fixture.state.tunFdRef.get() === replacement)
            assertIs<TunnelState.Connected>(fixture.tunnelController.state.value)
        }
    }

    @Test
    fun `chain cancellation propagates without reporting a failed engine or opening TUN`() = runTest {
        val engine = FakeEnginePlugin(
            id = EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            onStart = { throw kotlinx.coroutines.CancellationException("session replaced") },
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.TUN, manualEngine = engine.id),
        )

        val cancellation = kotlin.test.assertFailsWith<kotlinx.coroutines.CancellationException> {
            fixture.coordinator.run()
        }

        assertEquals("session replaced", cancellation.message)
        assertFalse(fixture.stopRequested.get())
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
        verify(exactly = 0) { fixture.tunnelGateway.start(any()) }
        verify(exactly = 0) { fixture.statsLogger.start() }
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

abstract class StartSequenceFixture {
    protected fun StartFixture.failureRouter(
        scope: kotlinx.coroutines.CoroutineScope,
        chain: ChainOrchestrator,
    ): RuntimeFailureRouter {
        val watchdog = EngineWatchdogCoordinator(
            scope = scope,
            healthMonitor = healthMonitor,
            enginePlugins = emptySet(),
            tunnelController = tunnelController,
            chainOrchestrator = chain,
            tunnelGateway = tunnelGateway,
            notificationFactory = mockk(relaxed = true),
            tunFdRef = state.tunFdRef,
            lockdownStartupFdRef = state.lockdownStartupFdRef,
            statsJobRef = AtomicReference(null),
            stopping = state.stopping,
            starting = AtomicBoolean(false),
            killswitchProvider = { killswitchValues.last() },
            stopVpnRequest = { stopRequested.set(true) },
            retryConfirmedFailure = { id ->
                val retry = coordinator.claimConfirmedFailure(id)
                if (retry != null) scope.launch { retry() }
                retry != null
            },
        )
        every { engineWatchdog.handleEngineFailure(any(), any()) } answers {
            watchdog.handleEngineFailure(firstArg(), secondArg())
        }
        return RuntimeFailureRouter().apply { bind { id, reason -> watchdog.handleEngineFailure(id, reason) } }
    }

    protected fun customTunBuilder(original: ParcelFileDescriptor): VpnService.Builder = mockk {
        every { addRoute("0.0.0.0", 0) } returns this@mockk
        every { addDisallowedApplication("ru.ozero.test") } returns this@mockk
        every { establish() } returns original
    }

    protected fun explicitPairFixture(mode: TrafficMode, result: ProbeResult): Pair<StartFixture, FakeEnginePlugin> {
        val first = FakeEnginePlugin(EngineId.BYEDPI, 3101, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(
            EngineId.SINGBOX,
            3102,
            capabilities = standaloneProxyCapabilities().copy(supportsUpstreamSocks = true),
        )
        second.probeResult = result
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = mode,
                manualEngine = EngineId.SINGBOX,
                singboxUseByeDpiUpstream = true,
            ),
        )
        if (mode == TrafficMode.TUN) {
            fixture.establishedTunFd()
            every { fixture.tunnelGateway.start(any()) } returns 0
        }
        return fixture to second
    }

    protected fun startFixture(
        vararg engines: EnginePlugin,
        settings: SettingsModel,
        settingsFlow: Flow<SettingsModel>? = null,
        stopping: Boolean = false,
        splitTunnelRulesProvider: SplitTunnelRulesProvider = SplitTunnelRulesProvider.NoOp,
        chainOrchestrator: ChainOrchestrator = ChainOrchestrator(engines.toSet()),
        history: EngineAttemptHistory? = null,
        network: () -> Any? = { null },
        configRevision: () -> Long = { 0L },
        vpnPermissionGranted: () -> Boolean = { true },
    ): StartFixture {
        val tunnelController = TunnelController()
        val healthMonitor = mockk<HealthMonitor>(relaxed = true)
        val statsLogger = mockk<TunnelStatsLogger>(relaxed = true)
        val engineWatchdog = mockk<EngineWatchdogCoordinator>(relaxed = true)
        val tunnelGateway = mockk<HevTunnelGateway>(relaxed = true)
        val tunBuilderHelper = mockk<TunBuilderHelper>(relaxed = true)
        val sessionRecorder = RecordingSessionStatsRecorder()
        val stopRequested = AtomicBoolean(false)
        val killswitchValues = mutableListOf<Boolean>()
        val settingsRepository = StaticSettingsRepository(settingsFlow ?: flowOf(settings))
        coEvery { healthMonitor.start(any()) } returns Unit
        every { statsLogger.start() } returns Unit
        every { engineWatchdog.startHealthKillswitchWatcher(any()) } returns Unit
        every { engineWatchdog.startStagnationWatchdog(any()) } returns Unit
        every { engineWatchdog.startPeerWatchdog(any()) } returns Unit
        every { engineWatchdog.handleEngineFailure(any(), any()) } answers {
            tunnelController.onEngineDied(firstArg(), secondArg())
            stopRequested.set(true)
            false
        }
        val collaborators = StartSequenceCollaborators(
            enginePlugins = engines.toSet(),
            chainOrchestrator = chainOrchestrator,
            tunnelController = tunnelController,
            tunnelGateway = tunnelGateway,
            healthMonitor = healthMonitor,
            tunBuilderHelper = tunBuilderHelper,
            engineWatchdog = engineWatchdog,
            statsLogger = statsLogger,
            splitTunnelRulesProvider = splitTunnelRulesProvider,
            settingsRepository = settingsRepository,
            sessionStatsRecorder = sessionRecorder,
        )
        val state = StartSequenceState(
            tunFdRef = AtomicReference(null),
            tunIfaceNameRef = AtomicReference(null),
            lockdownStartupFdRef = AtomicReference(null),
            sessionStartMsRef = AtomicReference(0L),
            sessionIdRef = AtomicReference(-1L),
            stopping = AtomicBoolean(stopping),
        )
        val coordinator = StartSequenceCoordinator(
            packageName = "ru.ozero.test",
            deps = collaborators,
            state = state,
            killswitchSetter = { killswitchValues += it },
            stopVpnRequest = { stopRequested.set(true) },
            attemptHistory = history,
            physicalNetwork = network,
            configRevision = configRevision,
            vpnPermissionGranted = vpnPermissionGranted,
        )
        return StartFixture(
            coordinator = coordinator,
            state = state,
            tunnelController = tunnelController,
            tunnelGateway = tunnelGateway,
            healthMonitor = healthMonitor,
            tunBuilderHelper = tunBuilderHelper,
            statsLogger = statsLogger,
            engineWatchdog = engineWatchdog,
            sessionRecorder = sessionRecorder,
            settingsRepository = settingsRepository,
            killswitchValues = killswitchValues,
            stopRequested = stopRequested,
        )
    }

    protected fun standaloneProxyCapabilities(
        providesLocalSocksWithoutUpstream: Boolean = true,
    ): EngineCapabilities = EngineCapabilities(
        supportsTcp = true,
        supportsUdp = true,
        supportsDoH = false,
        localOnly = true,
        requiresServer = false,
        supportsUpstreamSocks = false,
        providesLocalSocks = true,
        providesLocalSocksWithoutUpstream = providesLocalSocksWithoutUpstream,
    )

    protected fun tunnelCapabilities(): EngineCapabilities = EngineCapabilities(
        supportsTcp = true,
        supportsUdp = true,
        supportsDoH = false,
        localOnly = true,
        requiresServer = false,
        supportsUpstreamSocks = false,
        providesLocalSocks = true,
        providesLocalSocksWithoutUpstream = false,
    )

    protected data class StartFixture(
        val coordinator: StartSequenceCoordinator,
        val state: StartSequenceState,
        val tunnelController: TunnelController,
        val tunnelGateway: HevTunnelGateway,
        val healthMonitor: HealthMonitor,
        val tunBuilderHelper: TunBuilderHelper,
        val statsLogger: TunnelStatsLogger,
        val engineWatchdog: EngineWatchdogCoordinator,
        val sessionRecorder: RecordingSessionStatsRecorder,
        val settingsRepository: StaticSettingsRepository,
        val killswitchValues: List<Boolean>,
        val stopRequested: AtomicBoolean,
    ) {
        fun establishedTunFd(fd: ParcelFileDescriptor? = testFd()) =
            fd.also { tunFd ->
                val builder = mockk<VpnService.Builder> {
                    every { establish() } returns tunFd
                }
                every { tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns builder
                every { tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder
            }

        private fun testFd(): ParcelFileDescriptor = mockk(relaxed = true) {
            every { fd } returns 42
        }
    }

    protected class FakeEnginePlugin(
        override val id: EngineId,
        private val socksPort: Int = 2080,
        override val capabilities: EngineCapabilities,
        private val startResult: StartResult = StartResult.Success(socksPort),
        private val readyResult: EnginePlugin.ReadyResult = EnginePlugin.ReadyResult.Ready,
        private val preflightResult: EnginePreflight.Result? = null,
        private val onStart: suspend () -> Unit = {},
        private val onStop: () -> Unit = {},
    ) : EnginePlugin {
        val startedConfigs = mutableListOf<EngineConfig>()
        val startedUpstreams = mutableListOf<Upstream>()
        var stopCalls = 0
        var configBuilds = 0
        var preflightCalls = 0
        var probeCalls = 0
        var probeResult: ProbeResult = ProbeResult.Success(1L)
        var probeException: Exception? = null

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            onStart()
            startedUpstreams += upstream
            startedConfigs += config
            return startResult
        }

        override suspend fun stop() {
            onStop()
            stopCalls++
        }

        override suspend fun probe(): ProbeResult {
            probeCalls++
            probeException?.let { throw it }
            return probeResult
        }

        override fun stats(): Flow<EngineStats> = emptyFlow()
        override suspend fun awaitReady(): EnginePlugin.ReadyResult = readyResult
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig? = engineConfig()
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig? {
            configBuilds++
            return engineConfig()
        }

        override fun preflight(): EnginePreflight? {
            preflightCalls++
            return preflightResult?.let { result ->
                EnginePreflight { _ -> result }
            }
        }

        private fun engineConfig(): EngineConfig = when (id) {
            EngineId.BYEDPI -> EngineConfig.ByeDpi(socksPort = socksPort)
            EngineId.WARP -> EngineConfig.WarpProxy(socksPort = socksPort)
            EngineId.URNETWORK -> EngineConfig.Urnetwork(jwtToken = "test", socksPort = socksPort)
            EngineId.SINGBOX -> EngineConfig.Singbox(
                beanBlob = byteArrayOf(1),
                protocolType = 1,
                proxyMode = true,
            )
            EngineId.FPTN -> EngineConfig.Fptn(token = "test")
            EngineId.OPERA -> EngineConfig.Opera(proxyMode = true)
            EngineId.MASQUE -> EngineConfig.Masque(profileJson = "{}", transport = "AUTO")
            EngineId.GFVPN -> EngineConfig.GfVpn
        }
    }

    protected class ThrowingTunEngine(
        override val id: EngineId,
        private val socksPort: Int,
    ) : EnginePlugin, TunFdAcceptor {
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
            providesLocalSocks = true,
            providesLocalSocksWithoutUpstream = false,
        )
        val startedConfigs = mutableListOf<EngineConfig>()
        var stopCalls = 0

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            startedConfigs += config
            return StartResult.Success(socksPort)
        }

        override suspend fun stop() {
            stopCalls++
        }

        override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
        override fun stats(): Flow<EngineStats> = emptyFlow()
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig =
            EngineConfig.ByeDpi(socksPort = socksPort)
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig =
            EngineConfig.ByeDpi(socksPort = socksPort)
        override suspend fun tunSpec(): TunSpec = TunSpec(
            sessionName = "ThrowingTunEngine",
            mtu = 1500,
            blocking = true,
            ipv4Address = "10.0.0.2",
            ipv4PrefixLength = 32,
            dnsServers = listOf("1.1.1.1"),
        )
        override suspend fun attachTun(fd: Int): TunAttachResult = throw IllegalStateException("aidl dead")
    }

    protected class CustomTunEngine(
        override val id: EngineId,
        private val socksPort: Int,
        private val tunSpec: TunSpec? = defaultTunSpec(),
        private val onAttach: () -> TunAttachResult = { TunAttachResult.Success },
    ) : EnginePlugin, TunFdAcceptor {
        override val capabilities: EngineCapabilities = EngineCapabilities(
            supportsTcp = true,
            supportsUdp = true,
            supportsDoH = false,
            localOnly = true,
            requiresServer = false,
            supportsUpstreamSocks = false,
            providesLocalSocks = true,
            providesLocalSocksWithoutUpstream = false,
        )
        val startedConfigs = mutableListOf<EngineConfig>()
        val attachedFds = mutableListOf<Int>()

        override suspend fun start(config: EngineConfig, upstream: Upstream): StartResult {
            startedConfigs += config
            return StartResult.Success(socksPort)
        }

        override suspend fun stop() = Unit
        override suspend fun probe(): ProbeResult = ProbeResult.Success(1L)
        override fun stats(): Flow<EngineStats> = emptyFlow()
        override fun buildManualConfig(settings: SettingsModel?): EngineConfig = engineConfig()
        override fun buildProxyConfig(settings: SettingsModel?): EngineConfig = engineConfig()
        override suspend fun tunSpec(): TunSpec? = tunSpec

        override suspend fun attachTun(fd: Int): TunAttachResult {
            attachedFds += fd
            return onAttach()
        }

        private fun engineConfig(): EngineConfig = when (id) {
            EngineId.WARP -> EngineConfig.WarpProxy(socksPort = socksPort)
            EngineId.SINGBOX -> EngineConfig.Singbox(beanBlob = byteArrayOf(1), protocolType = 1, proxyMode = false)
            EngineId.OPERA -> EngineConfig.Opera()
            else -> EngineConfig.ByeDpi(socksPort = socksPort)
        }

        private companion object {
            fun defaultTunSpec(): TunSpec = TunSpec(
                sessionName = "CustomTunEngine",
                mtu = 1500,
                blocking = true,
                ipv4Address = "10.0.0.2",
                ipv4PrefixLength = 32,
                dnsServers = listOf("1.1.1.1"),
            )
        }
    }

    protected class StaticSettingsRepository(
        flow: Flow<SettingsModel>,
    ) : SettingsRepository {
        private val backing = flow
        var reads = 0
        var confirmations = 0

        override suspend fun confirmEngineSelection() {
            confirmations++
        }

        override val settings: Flow<SettingsModel>
            get() {
                reads++
                return backing
            }

        override suspend fun setSplitMode(mode: SplitTunnelMode) = Unit
        override suspend fun setIpv6Enabled(enabled: Boolean) = Unit
        override suspend fun setAutoStart(enabled: Boolean) = Unit
        override suspend fun setTrafficMode(mode: TrafficMode) = Unit
        override suspend fun setManualEngine(engine: EngineId?) = Unit
        override suspend fun setEngineAutoPriority(priority: List<EngineId>) = Unit
        override suspend fun setUrnetworkEnabled(enabled: Boolean) = Unit
        override suspend fun setUrnetworkJwt(jwt: String?) = Unit
        override suspend fun setUrnetworkCountryCode(code: String?) = Unit
        override suspend fun setByedpiWinningArgs(args: String?) = Unit
        override suspend fun setByedpiDefaultAccepted(accepted: Boolean) = Unit
        override suspend fun setByedpiUseUiMode(enabled: Boolean) = Unit
        override suspend fun setByedpiUiSettings(settings: ByeDpiUiSettings) = Unit
        override suspend fun setCustomDnsServers(servers: List<String>) = Unit
        override suspend fun setHostsMode(mode: HostsMode) = Unit
        override suspend fun setHosts(hosts: List<String>) = Unit
        override suspend fun setUiLocaleTag(tag: String?) = Unit
        override suspend fun setAppMode(mode: AppMode) = Unit
        override suspend fun setKillswitchEnabled(enabled: Boolean) = Unit
        override suspend fun setAlwaysOnBannerDismissed(dismissed: Boolean) = Unit
    }

    protected class StaticSplitTunnelRulesProvider(
        private val allowlist: Set<String>,
        private val blocklist: Set<String>,
    ) : SplitTunnelRulesProvider {
        var allowlistReads = 0
            private set
        var blocklistReads = 0
            private set

        override suspend fun allowlistPackages(): Set<String> {
            allowlistReads++
            return allowlist
        }

        override suspend fun blocklistPackages(): Set<String> {
            blocklistReads++
            return blocklist
        }
    }

    protected class DelayedSplitTunnelRulesProvider(
        private val allowlist: Set<String> = emptySet(),
        private val blocklist: Set<String> = emptySet(),
    ) : SplitTunnelRulesProvider {
        var allowlistReads = 0
            private set
        var blocklistReads = 0
            private set

        override suspend fun allowlistPackages(): Set<String> {
            allowlistReads++
            delay(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS + 1)
            return allowlist
        }

        override suspend fun blocklistPackages(): Set<String> {
            blocklistReads++
            delay(StartSequenceCoordinator.SETTINGS_READ_TIMEOUT_MS + 1)
            return blocklist
        }
    }

    protected data class SessionEnd(val id: Long, val rx: Long, val tx: Long, val status: SessionStatsRecorder.Status)

    protected class RecordingSessionStatsRecorder : SessionStatsRecorder {
        val startedEngines = mutableListOf<String>()
        val ends = mutableListOf<SessionEnd>()

        override suspend fun startSession(engineId: String, startedAt: Long): Long {
            startedEngines += engineId
            return startedEngines.size.toLong()
        }

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) {
            ends += SessionEnd(id, rxBytes, txBytes, status)
        }
    }
}

class StartSequenceRetryBoundaryTest : StartSequenceFixture() {

    @Test
    fun `auto does not repeat a duplicated engine after a startup failure`() = runTest {
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, first.id, second.id),
            ),
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } returns 0

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
    }

    @Test
    fun `auto stops retrying when the user changes to manual during a failed start`() = runTest {
        val initial = SettingsModel(
            trafficMode = TrafficMode.TUN,
            manualEngine = null,
            engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
        )
        val settings = MutableStateFlow(initial)
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
            onStart = { settings.value = initial.copy(manualEngine = EngineId.WARP) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(first, second, settings = initial, settingsFlow = settings)

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `revocation during failed start prevents the next candidate`() = runTest {
        lateinit var fixture: StartFixture
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = tunnelCapabilities(),
            startResult = StartResult.Failure("failed"),
            onStart = { fixture.state.stopping.set(true) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        fixture = startFixture(
            first,
            second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
        )
        fixture.coordinator.run()
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `failed TUN establishment is terminal even when kill switch blocks traffic`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(
                trafficMode = TrafficMode.TUN,
                killswitchEnabled = true,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
        )
        val lockdown = mockk<ParcelFileDescriptor>(relaxed = true)
        val lockdownBuilder = mockk<VpnService.Builder> { every { establish() } returns lockdown }
        val failedBuilder = mockk<VpnService.Builder> { every { establish() } returns null }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returnsMany
            listOf(lockdownBuilder, failedBuilder)
        every { fixture.engineWatchdog.handleEngineFailure(any(), any()) } returns true
        fixture.coordinator.run()
        assertEquals(0, second.startedConfigs.size)
        assertEquals(lockdown, fixture.state.lockdownStartupFdRef.get())
        verify(exactly = 0) { lockdown.close() }
    }

    @Test
    fun `failed TUN establishment does not retry after permission is revoked`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first,
            second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
            vpnPermissionGranted = { false },
        )
        val failedBuilder = mockk<VpnService.Builder> { every { establish() } returns null }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns failedBuilder

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
    }
}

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

class StartSequenceContinuationTest : StartSequenceFixture() {

    @Test
    fun `unconfirmed cleanup never excludes a candidate after timeout or connected failure`() = runTest {
        for (connected in listOf(false, true)) {
            val history = EngineAttemptHistory { 0L }
            val first = FakeEnginePlugin(
                EngineId.BYEDPI,
                capabilities = standaloneProxyCapabilities(),
                readyResult = if (connected) {
                    EnginePlugin.ReadyResult.Ready
                } else {
                    EnginePlugin.ReadyResult.Timeout("down")
                },
                onStop = { error("cleanup unconfirmed") },
            )
            val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
            val fixture = startFixture(
                first, second,
                settings = SettingsModel(
                    trafficMode = TrafficMode.PROXY,
                    manualEngine = null,
                    engineAutoPriority = listOf(first.id, second.id),
                ),
                network = { 1 },
                history = history,
            )
            fixture.coordinator.run()
            if (connected) checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id)).invoke()
            assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
            assertTrue(second.startedConfigs.isEmpty())
        }
    }

    @Test
    fun `auto closes the failed session with final counters before starting the next engine`() = runTest {
        val history = EngineAttemptHistory { 0L }
        lateinit var fixture: StartFixture
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(
            EngineId.WARP,
            capabilities = standaloneProxyCapabilities(),
            onStart = {
                assertEquals(-1L, fixture.state.sessionIdRef.get())
                assertEquals(1, fixture.sessionRecorder.ends.size)
            },
        )
        fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { 1 },
            history = history,
        )
        fixture.coordinator.run()
        fixture.tunnelController.updateStats(TunnelStats(1, 200, 1, 100, 1))
        fixture.tunnelController.updateStats(TunnelStats(5, 720, 4, 380, 2))
        val retry = checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        assertEquals(null, fixture.coordinator.claimConfirmedFailure(first.id))
        retry()
        assertEquals(2L, fixture.state.sessionIdRef.get())
        val expected = SessionEnd(1L, 280L, 520L, SessionStatsRecorder.Status.FAILED)
        assertEquals(listOf(expected), fixture.sessionRecorder.ends)
        assertTrue(history.candidates(1, listOf(first.id)).isEmpty())
    }

    @Test
    fun `manual engine startup failure never falls back to another available engine`() = runTest {
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            startResult = StartResult.Failure("failed"),
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = first.id,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { 1 },
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
        assertEquals(null, fixture.coordinator.claimConfirmedFailure(first.id))
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(first.id, any()) }
    }

    @Test
    fun `changing automatic priority during successful startup rejects the stale connection`() = runTest {
        val initial = SettingsModel(
            trafficMode = TrafficMode.PROXY,
            engineAutoPriority = listOf(EngineId.BYEDPI, EngineId.WARP),
        )
        val settings = MutableStateFlow(initial)
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStart = { settings.value = initial.copy(engineAutoPriority = initial.engineAutoPriority.reversed()) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second, settings = initial, settingsFlow = settings, history = history, network = { 1 },
        )

        fixture.coordinator.run()

        assertTrue(fixture.stopRequested.get())
        assertEquals(0, second.startedConfigs.size)
        assertEquals(null, history.lastSucceeded(1))
        assertEquals(null, fixture.coordinator.claimConfirmedFailure(first.id))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "connection changed during startup")
        }
    }

    @Test
    fun `configuration revision changed during startup rejects the stale connection`() = runTest {
        var revision = 1L
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStart = { revision++ },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { 1 },
            configRevision = { revision },
        )

        fixture.coordinator.run()

        assertTrue(fixture.stopRequested.get())
        assertEquals(null, history.lastSucceeded(1))
        assertEquals(null, fixture.coordinator.claimConfirmedFailure(first.id))
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `configuration revision changed during a failed startup prevents retry and history updates`() = runTest {
        var revision = 1L
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            startResult = StartResult.Failure("failed"),
            onStart = { revision++ },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { 1 },
            configRevision = { revision },
        )

        fixture.coordinator.run()

        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

    @Test
    fun `failure for another engine cannot claim the active automatic retry`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            network = { 1 },
        )
        fixture.coordinator.run()

        assertEquals(null, fixture.coordinator.claimConfirmedFailure(second.id))
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        retry()

        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
    }

    @Test
    fun `disconnecting session cannot claim an automatic retry`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            network = { 1 },
        )
        fixture.coordinator.run()
        fixture.tunnelController.onDisconnecting()

        assertEquals(null, fixture.coordinator.claimConfirmedFailure(first.id))
        assertEquals(0, first.stopCalls)
        assertEquals(0, second.startedConfigs.size)
    }

    @Test
    fun `network change after retry claim reports interruption without starting another engine`() = runTest {
        var network = 1
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { network },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)
        network = 2

        retry()

        assertEquals(0, first.stopCalls)
        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

    @Test
    fun `failed engine cleanup blocks auto retry and does not cache an unconfirmed failure`() = runTest {
        var stopAttempts = 0
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStop = {
                stopAttempts++
                error("stop failed")
            },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { 1 },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)

        retry()

        assertEquals(1, stopAttempts)
        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic cleanup failed")
        }
    }

    @Test
    fun `cancellation during engine cleanup propagates without retry or failed engine history`() = runTest {
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStop = { throw kotlinx.coroutines.CancellationException("cancel cleanup") },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { 1 },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)

        assertFailsWith<kotlinx.coroutines.CancellationException> { retry() }

        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `stop during auto cleanup prevents the next engine and does not record failure`() = runTest {
        lateinit var fixture: StartFixture
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStop = { fixture.state.stopping.set(true) },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { 1 },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)

        retry()

        assertEquals(1, first.stopCalls)
        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `configuration revision changed during cleanup interrupts automatic continuation`() = runTest {
        var revision = 1L
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStop = { revision++ },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { 1 },
            configRevision = { revision },
        )
        fixture.coordinator.run()
        val retry = fixture.coordinator.claimConfirmedFailure(first.id)
        assertTrue(retry != null)

        retry()

        assertEquals(1, first.stopCalls)
        assertEquals(0, second.startedConfigs.size)
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

    @Test
    fun `permission check failure after TUN establishment error does not start another engine`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(manualEngine = null, engineAutoPriority = listOf(first.id, second.id)),
            vpnPermissionGranted = { error("permission service unavailable") },
        )
        val failedBuilder = mockk<VpnService.Builder> { every { establish() } returns null }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any()) } returns failedBuilder

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(0, second.startedConfigs.size)
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(first.id, "VPN interface unavailable") }
        assertTrue(fixture.stopRequested.get())
    }
}
