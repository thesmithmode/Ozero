package ru.ozero.commonvpn

import java.time.Duration
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowSystemClock
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidEngineAttemptHistoryTest {
    @Test
    fun `configuration invalidation advances the shared revision`() {
        val revision = AndroidEngineAttemptHistory.revision()

        AndroidEngineAttemptHistory.invalidate()

        assertEquals(revision + 1, AndroidEngineAttemptHistory.revision())
    }

    @Test
    fun `configuration invalidation forgets failures and successful engines across networks`() {
        val history = AndroidEngineAttemptHistory.instance
        val failedNetwork = Any()
        val successfulNetwork = Any()
        try {
            history.failed(failedNetwork, EngineId.BYEDPI)
            history.succeeded(successfulNetwork, EngineId.WARP)

            AndroidEngineAttemptHistory.invalidate()

            assertEquals(listOf(EngineId.BYEDPI), history.candidates(failedNetwork, listOf(EngineId.BYEDPI)))
            assertNull(history.lastSucceeded(successfulNetwork))
        } finally {
            AndroidEngineAttemptHistory.invalidate()
        }
    }

    @Test
    fun `failure expires after ten minutes including deep sleep`() {
        val history = AndroidEngineAttemptHistory.instance
        val network = Any()
        val order = listOf(EngineId.WARP)
        try {
            history.failed(network, EngineId.WARP)
            assertEquals(emptyList(), history.candidates(network, order))
            ShadowSystemClock.simulateDeepSleep(Duration.ofMinutes(10))
            assertEquals(order, history.candidates(network, order))
        } finally {
            AndroidEngineAttemptHistory.invalidate()
        }
    }
}
