package ru.ozero.commonvpn

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.StartResult
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class StartSequenceNoHistoryTest : StartSequenceFixture() {
    @Test
    fun `automatic startup continues after a failure when history is unavailable`() = runTest {
        val first = FakeEnginePlugin(
            EngineId.BYEDPI,
            capabilities = standaloneProxyCapabilities(),
            startResult = StartResult.Failure("unavailable"),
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
        )

        fixture.coordinator.run()

        assertEquals(1, first.startedConfigs.size)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(second.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
    }

    @Test
    fun `confirmed disconnect continues automatic selection when history is unavailable`() = runTest {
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
        fixture.coordinator.run()
        val retry = assertNotNull(fixture.coordinator.claimConfirmedFailure(first.id))

        retry()

        assertEquals(1, first.stopCalls)
        assertEquals(1, second.startedConfigs.size)
        assertEquals(second.id, assertIs<TunnelState.Connected>(fixture.tunnelController.state.value).engineId)
    }
}
