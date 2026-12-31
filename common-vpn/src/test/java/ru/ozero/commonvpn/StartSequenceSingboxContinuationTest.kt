package ru.ozero.commonvpn

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StartSequenceSingboxContinuationTest : StartSequenceFixture() {
    @Test
    fun `confirmed singbox failure continues only in auto and follows priority`() = runTest {
        for (manual in listOf(true, false)) {
            val events = mutableListOf<String>()
            val singbox = FakeEnginePlugin(
                EngineId.SINGBOX, capabilities = standaloneProxyCapabilities(),
                onStart = { events += "start singbox" }, onStop = { events += "stop singbox" },
            )
            val warp = FakeEnginePlugin(
                EngineId.WARP, capabilities = standaloneProxyCapabilities(),
                onStart = { events += "start warp" }, onStop = { events += "stop warp" },
            )
            val fptn = FakeEnginePlugin(
                EngineId.FPTN, capabilities = standaloneProxyCapabilities(),
                onStart = { events += "start fptn" }, onStop = { events += "stop fptn" },
            )
            val fixture = startFixture(
                fptn, singbox, warp,
                settings = SettingsModel(
                    trafficMode = TrafficMode.PROXY,
                    manualEngine = if (manual) EngineId.SINGBOX else null,
                    engineAutoPriority = listOf(EngineId.SINGBOX, EngineId.WARP, EngineId.FPTN),
                ),
                network = { 1 },
            )

            fixture.coordinator.run()
            val retry = fixture.coordinator.claimConfirmedFailure(EngineId.SINGBOX)
            if (manual) {
                assertNull(retry)
                assertEquals(listOf("start singbox"), events)
            } else {
                checkNotNull(retry).invoke()
                assertEquals(listOf("start singbox", "stop singbox", "start warp"), events)
                assertNull(fixture.coordinator.claimConfirmedFailure(EngineId.SINGBOX))
            }
        }
    }
}
