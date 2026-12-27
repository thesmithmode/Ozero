package ru.ozero.commonvpn

import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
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

class StartSequenceRecoveryBehaviorTest : StartSequenceFixture() {
    @Test
    fun `auto continues after a startup timeout and a later confirmed disconnect`() = runTest {
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("unreachable"),
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val third = FakeEnginePlugin(EngineId.SINGBOX, capabilities = standaloneProxyCapabilities())
        val ordered = listOf(first.id, second.id, third.id)
        val fixture = startFixture(
            first, second, third,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = ordered),
            history = history,
            network = { 1 },
        )

        fixture.coordinator.run()

        assertEquals(second.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        assertEquals(listOf(second.id, third.id), history.candidates(1, ordered))
        assertEquals(second.id, history.lastSucceeded(1))
        val retry = checkNotNull(fixture.coordinator.claimConfirmedFailure(second.id))
        retry()

        assertEquals(third.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(1, third.startedConfigs.size)
        assertEquals(listOf(third.id), history.candidates(1, ordered))
        assertEquals(third.id, history.lastSucceeded(1))
        assertNull(fixture.coordinator.claimConfirmedFailure(third.id))
    }

    @Test
    fun `manual connection ignores cached automatic failure and does not offer fallback on disconnect`() = runTest {
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val selected = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val third = FakeEnginePlugin(EngineId.SINGBOX, capabilities = standaloneProxyCapabilities())
        history.failed(1, selected.id)
        val fixture = startFixture(
            first, selected, third,
            settings = SettingsModel(
                trafficMode = TrafficMode.PROXY,
                manualEngine = selected.id,
                engineAutoPriority = listOf(first.id, selected.id, third.id),
            ),
            history = history,
            network = { 1 },
        )

        fixture.coordinator.run()

        assertEquals(selected.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        assertEquals(listOf(selected.id), history.candidates(1, listOf(selected.id)))
        assertNull(fixture.coordinator.claimConfirmedFailure(selected.id))
        assertTrue(first.startedConfigs.isEmpty())
        assertEquals(1, selected.startedConfigs.size)
        assertTrue(third.startedConfigs.isEmpty())
    }

    @Test
    fun `automatic priority change after disconnect claim prevents stale retry`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val initial = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id))
        val settings = MutableStateFlow(initial)
        val history = EngineAttemptHistory { 0L }
        val fixture = startFixture(
            first, second, settings = initial, settingsFlow = settings, history = history, network = { 1 },
        )
        fixture.coordinator.run()
        val retry = checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        settings.value = initial.copy(engineAutoPriority = initial.engineAutoPriority.reversed())

        retry()

        assertEquals(0, first.stopCalls)
        assertTrue(second.startedConfigs.isEmpty())
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

    @Test
    fun `terminal readiness failure is remembered only on the network where it happened`() = runTest {
        val history = EngineAttemptHistory { 0L }
        val engine = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            readyResult = EnginePlugin.ReadyResult.Timeout("unreachable"),
        )
        val fixture = startFixture(
            engine,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id),
            history = history,
            network = { 1 },
        )

        fixture.coordinator.run()

        assertTrue(fixture.stopRequested.get())
        assertEquals(emptyList(), history.candidates(1, listOf(engine.id)))
        assertEquals(listOf(engine.id), history.candidates(2, listOf(engine.id)))
        verify(exactly = 1) { fixture.engineWatchdog.handleEngineFailure(engine.id, "proxy awaitReady fail") }
    }

    @Test
    fun `automatic connection with an unknown network cannot claim an automatic retry`() = runTest {
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            network = { null },
        )

        fixture.coordinator.run()

        assertEquals(first.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
        assertNull(fixture.coordinator.claimConfirmedFailure(first.id))
        assertTrue(second.startedConfigs.isEmpty())
    }


    @Test
    fun `settings becoming unavailable after disconnect prevents retry and reports interruption`() = runTest {
        var settingsAvailable = true
        val first = FakeEnginePlugin(EngineId.BYEDPI, capabilities = standaloneProxyCapabilities())
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val initial = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id))
        val settings = flow {
            check(settingsAvailable) { "settings unavailable" }
            emit(initial)
        }
        val history = EngineAttemptHistory { 0L }
        val fixture = startFixture(
            first, second, settings = initial, settingsFlow = settings, history = history, network = { 1 },
        )
        fixture.coordinator.run()
        val retry = checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id))
        settingsAvailable = false

        retry()

        assertEquals(0, first.stopCalls)
        assertTrue(second.startedConfigs.isEmpty())
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

    @Test
    fun `network change during cleanup prevents retry and does not cache the disconnect`() = runTest {
        var network = 1
        val history = EngineAttemptHistory { 0L }
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            onStop = { network = 2 },
        )
        val second = FakeEnginePlugin(EngineId.WARP, capabilities = standaloneProxyCapabilities())
        val fixture = startFixture(
            first, second,
            settings = SettingsModel(trafficMode = TrafficMode.PROXY, engineAutoPriority = listOf(first.id, second.id)),
            history = history,
            network = { network },
        )
        fixture.coordinator.run()
        val retry = checkNotNull(fixture.coordinator.claimConfirmedFailure(first.id))

        retry()

        assertEquals(1, first.stopCalls)
        assertTrue(second.startedConfigs.isEmpty())
        assertEquals(listOf(first.id), history.candidates(1, listOf(first.id)))
        assertEquals(listOf(first.id), history.candidates(2, listOf(first.id)))
        verify(exactly = 1) {
            fixture.engineWatchdog.handleEngineFailure(first.id, "automatic retry interrupted")
        }
    }

}
