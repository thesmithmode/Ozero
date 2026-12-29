package ru.ozero.commonvpn

import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ru.ozero.enginescore.EngineId
import ru.ozero.enginescore.EnginePlugin
import ru.ozero.enginescore.settings.SettingsModel
import ru.ozero.enginescore.settings.TrafficMode
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class StartSequenceHistoryRevisionTest : StartSequenceFixture() {
    @Test
    fun `configuration invalidation during network check prevents stale failure`() = runTest {
        for (invalidate in listOf(false, true)) {
            val history = AndroidEngineAttemptHistory.instance
            val network = Any()
            val revision = AndroidEngineAttemptHistory.revision()
            var stopped = false
            var checkedAfterStop = false
            var invalidated = false
            val engine = FakeEnginePlugin(
                EngineId.BYEDPI,
                capabilities = standaloneProxyCapabilities(),
                readyResult = EnginePlugin.ReadyResult.Timeout("unreachable"),
                onStop = { stopped = true },
            )
            try {
                val fixture = startFixture(
                    engine,
                    settings = SettingsModel(trafficMode = TrafficMode.PROXY, manualEngine = engine.id),
                    history = history,
                    network = {
                        val shouldInvalidate = stopped && checkedAfterStop && invalidate
                        if (shouldInvalidate && !invalidated) {
                            AndroidEngineAttemptHistory.invalidate()
                            invalidated = true
                        }
                        if (stopped) checkedAfterStop = true
                        network
                    },
                    configRevision = AndroidEngineAttemptHistory::revision,
                )

                fixture.coordinator.run()

                assertEquals(invalidate, invalidated)
                assertEquals(revision + if (invalidate) 1 else 0, AndroidEngineAttemptHistory.revision())
                val expected = if (invalidate) listOf(engine.id) else emptyList()
                assertEquals(expected, history.candidates(network, listOf(engine.id)))
            } finally {
                AndroidEngineAttemptHistory.invalidate()
            }
        }
    }
}
