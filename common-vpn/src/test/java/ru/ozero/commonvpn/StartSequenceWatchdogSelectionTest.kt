package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class StartSequenceWatchdogSelectionTest : StartSequenceFixture() {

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
}
