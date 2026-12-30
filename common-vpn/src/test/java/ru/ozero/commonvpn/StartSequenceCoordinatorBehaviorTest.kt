package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.ChainOrchestrator
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.TunAttachResult
import ru.ozero.enginescore.TunFdAcceptor
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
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
}
