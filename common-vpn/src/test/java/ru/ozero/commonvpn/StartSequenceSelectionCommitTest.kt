package ru.ozero.commonvpn

import android.net.VpnService
import android.os.ParcelFileDescriptor
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StartSequenceSelectionCommitTest : StartSequenceFixture() {
    private val order = listOf(EngineId.BYEDPI, EngineId.WARP)
    private val history = EngineAttemptHistory { 0L }
    private val auto = SettingsModel(
        trafficMode = TrafficMode.PROXY,
        manualEngine = null,
        engineAutoPriority = order,
        killswitchEnabled = false,
    )

    @Test
    fun `missing settings after startup prevent committing success and scheduling fallback`() = runTest {
        var available = true
        val first = FakeEnginePlugin(
            EngineId.BYEDPI, capabilities = standaloneProxyCapabilities(), onStart = { available = false },
        )
        val next = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, next, settings = auto, network = { 1 }, history = history,
            settingsFlow = flow {
                if (!available) awaitCancellation()
                emit(auto)
            },
        )

        fixture.coordinator.run()

        assertNull(history.lastSucceeded(1))
        assertNull(fixture.coordinator.claimConfirmedFailure(first.id))
        assertTrue(next.startedConfigs.isEmpty())
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "connection changed during startup")
        }
    }

    @Test
    fun `changing only automatic priority preserves the explicit manual choice`() = runTest {
        var saved = auto.copy(manualEngine = EngineId.BYEDPI)
        val selected = FakeEnginePlugin(
            EngineId.BYEDPI, capabilities = standaloneProxyCapabilities(),
            onStart = { saved = saved.copy(engineAutoPriority = order.reversed()) },
        )
        val fixture = startFixture(
            selected, settings = saved, network = { 1 }, history = history, settingsFlow = flow { emit(saved) },
        )

        fixture.coordinator.run()

        assertEquals(selected.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        assertEquals(selected.id, history.lastSucceeded(1))
        assertNull(fixture.coordinator.claimConfirmedFailure(selected.id))
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `unconfirmed cleanup after manual timeout does not blacklist the engine`() = runTest {
        var cleanupAttempted = false
        val selected = FakeEnginePlugin(
            EngineId.BYEDPI, capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("not ready"),
            onStop = {
                cleanupAttempted = true
                error("not stopped")
            },
        )
        val fixture = startFixture(
            selected, settings = auto.copy(manualEngine = selected.id), network = { 1 }, history = history,
        )

        fixture.coordinator.run()

        assertTrue(cleanupAttempted)
        assertEquals(order, history.candidates(1, order))
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(selected.id, "proxy awaitReady fail") }
    }

    @Test
    fun `permission lost while reloading settings after a failed TUN prevents the next attempt`() = runTest {
        var stopped = false
        var permission = true
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities(), onStop = { stopped = true })
        val next = FakeEnginePlugin(EngineId.WARP, capabilities = tunnelCapabilities())
        val tun = auto.copy(trafficMode = TrafficMode.TUN)
        val fixture = startFixture(
            first, next, settings = tun, network = { 1 }, history = history,
            vpnPermissionGranted = { permission },
            settingsFlow = flow {
                if (stopped) permission = false
                emit(tun)
            },
        )
        fixture.establishedTunFd(null)

        fixture.coordinator.run()

        assertEquals(1, first.stopCalls)
        assertTrue(next.startedConfigs.isEmpty())
        assertEquals(order, history.candidates(1, order))
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted") }
    }

    @Test
    fun `stop during tunnel startup prevents session publication and success history`() = runTest {
        val selected = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            selected, settings = auto.copy(trafficMode = TrafficMode.TUN, manualEngine = selected.id),
            history = history, network = { 1 },
        )
        fixture.establishedTunFd()
        every { fixture.tunnelGateway.start(any()) } answers {
            fixture.state.stopping.set(true)
            0
        }

        fixture.coordinator.run()

        assertTrue(fixture.state.stopping.get())
        assertTrue(fixture.sessionRecorder.startedEngines.isEmpty())
        assertNull(history.lastSucceeded(1))
        verify(exactly = 0) { fixture.statsLogger.start() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }

    @Test
    fun `cancellation during lockdown establishment releases the returned descriptor once`() = runTest {
        val selected = FakeEnginePlugin(EngineId.BYEDPI, capabilities = tunnelCapabilities())
        val fixture = startFixture(
            selected, settings = auto.copy(trafficMode = TrafficMode.TUN, killswitchEnabled = true),
        )
        val lockdown = mockk<ParcelFileDescriptor>(relaxed = true)
        val builder = mockk<VpnService.Builder>()
        val startup = launch(start = CoroutineStart.LAZY) { fixture.coordinator.run() }
        every { fixture.tunBuilderHelper.buildTunBuilder(any(), any(), any(), any()) } returns builder
        every { builder.establish() } answers {
            startup.cancel()
            lockdown
        }

        startup.start()
        startup.join()

        assertTrue(startup.isCancelled)
        assertNull(fixture.state.lockdownStartupFdRef.get())
        assertTrue(selected.startedConfigs.isEmpty())
        verify(exactly = 1) { lockdown.close() }
        verify(exactly = 0) { fixture.engineWatchdog.handleEngineFailure(any(), any()) }
    }
}
