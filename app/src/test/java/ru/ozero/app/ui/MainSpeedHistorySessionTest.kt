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
    @Suppress("UNCHECKED_CAST")
    private fun sessionTotals(stats: TunnelStats, now: Long, elapsedNow: Long = 0L): List<SpeedSample> {
        val companion = MainViewModel::class.java.getDeclaredField("Companion").apply { isAccessible = true }.get(null)
        val method = companion.javaClass.getDeclaredMethod(
            "buildSpeedHistoryFromSessionTotals",
            TunnelStats::class.java,
            Long::class.javaPrimitiveType,
            Long::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return method.invoke(companion, stats, now, elapsedNow) as List<SpeedSample>
    }

    @Test
    fun sessionTotalsRejectMissingOrNonPositiveElapsedTime() {
        val stats = TunnelStats(1, 200L, 2, 400L, 2_000L, sessionStartMs = 1_000L)
        val noSession = stats.copy(sessionStartMs = 0)
        assertTrue(sessionTotals(noSession, 2_000L).isEmpty())
        assertTrue(sessionTotals(stats, 999L).isEmpty())
        assertTrue(sessionTotals(stats, 1_000L).isEmpty())
        val samples = sessionTotals(stats, 2_000L)
        assertTrue(samples.isNotEmpty())
        assertEquals(400f, samples.last().rxBps, 0f)
        assertEquals(200f, samples.last().txBps, 0f)
    }

    @Test
    fun sessionTotalsUseElapsedTimeWithoutBackfillingCorrectedWallClock() {
        val stats = TunnelStats(
            0, 50_000L, 0, 100_000L, 0L,
            sessionStartMs = 100_000L,
            sessionStartElapsedMs = 10_000L,
        )
        val elapsedNow = 20_000L
        for (wallNow in listOf(90_000L, 101_000L, 200_000L)) {
            val restored = sessionTotals(stats, wallNow, elapsedNow)
            assertEquals(listOf(SpeedSample(wallNow, 10_000f, 5_000f)), restored)
            val next = SpeedSample(wallNow + 1_000L, 123f, 456f)
            assertEquals(restored + next, appendLiveSpeedSample(restored, next, 100))
        }
        val unchanged = sessionTotals(stats, 110_000L, elapsedNow)
        assertEquals(10, unchanged.size)
        assertEquals((101_000L..110_000L step 1_000L).toList(), unchanged.map { it.tsMs })
        assertTrue(unchanged.all { it.rxBps == 10_000f && it.txBps == 5_000f })
        assertTrue(sessionTotals(stats, 200_000L, 10_000L).isEmpty())
    }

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

    @Test
    fun liveClockRollbackStartsNewChartWindowAndKeepsCurrentRatesVisible() {
        val first = SpeedSample(1_798_720_000_000L, 100f, 50f)
        val second = SpeedSample(first.tsMs + 1_000L, 200f, 75f)
        val third = SpeedSample(second.tsMs + 1_000L, 300f, 100f)
        val initial = appendLiveSpeedSample(emptyList(), first, 2)
        val next = appendLiveSpeedSample(initial, second, 2)
        val bounded = appendLiveSpeedSample(next, third, 2)
        assertEquals(listOf(second, third), bounded)

        val corrected = SpeedSample(third.tsMs - 120_000L, 125f, 25f)
        val restarted = appendLiveSpeedSample(bounded, corrected, 2)
        assertEquals(listOf(corrected), restarted)
        val subsequent = SpeedSample(corrected.tsMs + 1_000L, 150f, 35f)
        val live = appendLiveSpeedSample(restarted, subsequent, 2)
        assertEquals(listOf(corrected, subsequent), live)
        assertEquals(
            listOf(125f to 25f, 150f to 35f),
            bucketizeTimeAligned(live, 60_000L, 60).takeLast(2),
        )
    }
}
