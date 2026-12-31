package ru.ozero.commonvpn

import android.net.VpnService
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineAttemptHistory
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class StartSequenceContinuationTest : StartSequenceFixture() {

    @Test
    fun `private cancellation and persistent storage failure do not stop auto continuation`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { 1 },
        )
        var attempts = 0
        fixture.sessionRecorder.beforeEnd = {
            attempts++
            if (attempts == 1) throw kotlinx.coroutines.CancellationException("operation cancelled")
            error("storage unavailable")
        }
        fixture.coordinator.run()
        checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id)).invoke()

        assertEquals(3, attempts)
        assertEquals(1, first.stopCalls)
        assertTrue(second.startedConfigs.isNotEmpty())
        assertEquals(2L, fixture.state.sessionIdRef.get())
    }

    @Test
    fun `storage failure does not prevent cleanup and next auto candidate`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = null,
                engineAutoPriority = listOf(first.id, second.id),
            ),
            network = { 1 },
        )
        var attempts = 0
        fixture.sessionRecorder.beforeEnd = {
            attempts++
            if (attempts == 1) error("storage unavailable")
        }
        fixture.coordinator.run()
        fixture.tunnelController.updateStats(TunnelStats(1, 200, 1, 100, 1))
        fixture.tunnelController.updateStats(TunnelStats(5, 720, 4, 380, 2))

        checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id)).invoke()

        assertEquals(1, first.stopCalls)
        assertTrue(second.startedConfigs.isNotEmpty())
        assertEquals(2L, fixture.state.sessionIdRef.get())
        assertEquals(2, attempts)
        assertEquals(
            listOf(SessionEnd(1L, 280L, 520L, SessionStatsRecorder.Status.FAILED)),
            fixture.sessionRecorder.ends,
        )
    }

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
    fun `auto captures the failed session with final counters before starting the next engine`() = runTest {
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
