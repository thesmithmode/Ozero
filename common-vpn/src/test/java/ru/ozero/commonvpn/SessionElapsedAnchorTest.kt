package ru.ozero.commonvpn

import android.os.SystemClock
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import ru.ozero.enginescore.EngineId
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class SessionElapsedAnchorTest {
    @Test
    fun elapsedReceiptIncludesSleepAndIsFrozenBeforeRetryOrReplacement() = runBlocking {
        val controller = TunnelController()
        val first = connect(controller)
        val recorder = RecordingEnds()
        val id = AtomicReference(1L)
        val wallStart = AtomicReference(System.currentTimeMillis() + 60_000L)
        val anchor = AtomicReference<SessionElapsedAnchor?>(SessionElapsedAnchor(1L, first.elapsedStartMs))
        assertNull(controller.stats.value)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(15))
        controller.onDisconnecting()

        val receipt = assertNotNull(
            recorder.claimSessionEnd(id, wallStart, controller, SessionStatsRecorder.Status.DISCONNECTED, anchor),
        )
        assertNull(anchor.get())
        assertEquals(-1L, id.get())

        controller.reset()
        val second = connect(controller)
        val replacement = SessionElapsedAnchor(2L, second.elapsedStartMs)
        id.set(2L)
        anchor.set(replacement)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(5))
        receipt()
        assertEquals(listOf(1L to 15_000L), recorder.durations)
        assertEquals(replacement, anchor.get())
        assertEquals(2L, id.get())
    }

    @Test
    fun mismatchedElapsedAnchorDoesNotReplaceLegacyFallbackOrConsumeNewOwner() = runBlocking {
        val recorder = RecordingEnds()
        val replacement = SessionElapsedAnchor(2L, SystemClock.elapsedRealtime())
        val anchor = AtomicReference<SessionElapsedAnchor?>(replacement)
        val controller = TunnelController()
        val receipt = assertNotNull(
            recorder.claimSessionEnd(
                AtomicReference(1L),
                AtomicReference(System.currentTimeMillis() + 60_000L),
                controller,
                SessionStatsRecorder.Status.FAILED,
                anchor,
            ),
        )
        receipt()
        assertEquals(listOf(1L to 0L), recorder.durations)
        assertEquals(replacement, anchor.get())
    }

    @Test
    fun absentElapsedAnchorRetainsExistingWallClockDuration() = runBlocking {
        val recorder = RecordingEnds()
        val start = System.currentTimeMillis() - 1_000L
        val receipt = assertNotNull(
            recorder.claimSessionEnd(
                AtomicReference(1L), AtomicReference(start), TunnelController(),
                SessionStatsRecorder.Status.DISCONNECTED,
            ),
        )
        receipt()
        assertEquals(listOf(1L to (recorder.endedAt.single() - start).coerceAtLeast(0L)), recorder.durations)
    }

    @Test
    fun notificationDefaultElapsedClockIgnoresWallCorrectionAfterDeviceSleep() {
        val controller = TunnelController()
        connect(controller)
        ShadowSystemClock.simulateDeepSleep(Duration.ofSeconds(15))
        controller.updateStats(TunnelStats(0L, 0L, 0L, 0L, System.currentTimeMillis()))
        val snapshot = assertNotNull(controller.stats.value)
        val corrected = NotificationStatsFormatter.format(snapshot, "", nowMs = snapshot.sessionStartMs + 75_000L)
        val default = NotificationStatsFormatter.format(snapshot, "")

        assertEquals("00:15", corrected.substringAfterLast("  "))
        assertEquals("00:15", default.substringAfterLast("  "))
    }

    private fun connect(controller: TunnelController): TunnelController.ConnectedSession {
        controller.onProbing(EngineId.WARP)
        controller.onConnecting(EngineId.WARP)
        return assertNotNull(controller.onEngineStarted(EngineId.WARP, 1080))
    }

    private class RecordingEnds : SessionStatsRecorder by SessionStatsRecorder.NoOp {
        val durations = mutableListOf<Pair<Long, Long>>()
        val endedAt = mutableListOf<Long>()

        override suspend fun endSession(
            id: Long,
            endedAt: Long,
            rxBytes: Long,
            txBytes: Long,
            durationMs: Long,
            status: SessionStatsRecorder.Status,
        ) {
            assertEquals(0L, rxBytes)
            assertEquals(0L, txBytes)
            durations += id to durationMs
            this.endedAt += endedAt
        }
    }
}
