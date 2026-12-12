package ru.ozero.app.ui

import androidx.lifecycle.viewModelScope
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
import ru.ozero.app.ui.settings.engines.FakeUrnetworkBridge
import ru.ozero.commonvpn.HealthMonitor
import ru.ozero.commonvpn.TunnelController
import ru.ozero.commonvpn.TunnelStats
import ru.ozero.enginescore.EngineId

@OptIn(ExperimentalCoroutinesApi::class)
class MainSpeedHistorySessionTest {
    @Test
    fun recreatedModelKeepsLiveRatesUntilTheControllerResets() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val controller = TunnelController()
        val models = mutableListOf<MainViewModel>()
        fun model() = MainViewModel(
            controller,
            HealthMonitor(),
            FakeSettingsRepo(),
            FakeUrnetworkBridge(),
            mockk(),
            emptySet(),
        ).also(models::add)

        try {
            val original = model()
            runCurrent()
            controller.onProbing(EngineId.WARP)
            controller.onConnecting(EngineId.WARP)
            controller.onEngineStarted(EngineId.WARP, 1080)
            controller.updateStats(TunnelStats(1, 100L, 2, 200L, 1_000L))
            runCurrent()
            controller.updateStats(TunnelStats(3, 600L, 8, 2_200L, 2_000L))
            runCurrent()
            val history = original.speedHistory.value
            assertEquals(2, history.size)
            assertEquals(0f, history.first().rxBps, 0f)
            assertTrue(history.last().rxBps > history.last().txBps)
            assertTrue(history.last().txBps > 0f)
            original.viewModelScope.cancel()

            val restored = model()
            assertEquals(history, restored.speedHistory.value)
            runCurrent()
            assertEquals(history, restored.speedHistory.value.take(2))
            controller.reset()
            runCurrent()
            assertTrue(restored.speedHistory.value.isEmpty())
            assertTrue(model().speedHistory.value.isEmpty())
        } finally {
            models.forEach { it.viewModelScope.cancel() }
            Dispatchers.resetMain()
        }
    }
}
