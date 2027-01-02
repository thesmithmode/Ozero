package ru.ozero.commonvpn

import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SessionEndWritesTest {
    @Test
    fun `private cancellation is retried while queue scope is active`() = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        var attempts = 0
        writes.submit(
            SessionEndReceipt(1L) {
                attempts++
                if (attempts == 1) throw CancellationException("operation cancelled")
            },
        )
        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(2, attempts)
    }

    @Test
    fun `permanent failure stops after three attempts and releases receipt`() = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        var attempts = 0
        val receipt = SessionEndReceipt(2L) {
            attempts++
            error("private detail")
        }
        writes.submit(receipt)
        runCurrent()
        advanceTimeBy(199)
        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, attempts)
        advanceTimeBy(399)
        runCurrent()
        assertEquals(2, attempts)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(3, attempts)
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(3, attempts)
        writes.submit(SessionEndReceipt(2L) { attempts++ })
        runCurrent()
        assertEquals(4, attempts)
    }

    @Test
    fun `cancellation before or during write releases receipt`() = runTest {
        var activeScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob())
        val scope = object : CoroutineScope {
            override val coroutineContext get() = activeScope.coroutineContext
        }
        val writes = SessionEndWriteQueue(scope)
        var attempts = 0
        writes.submit(SessionEndReceipt(3L) { attempts++ })
        activeScope.cancel()
        runCurrent()
        activeScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob())
        writes.submit(
            SessionEndReceipt(3L) {
                attempts++
                kotlinx.coroutines.awaitCancellation()
            },
        )
        runCurrent()
        assertEquals(1, attempts)
        activeScope.cancel()
        runCurrent()
        activeScope = CoroutineScope(backgroundScope.coroutineContext + SupervisorJob())
        writes.submit(SessionEndReceipt(3L) { attempts++ })
        runCurrent()
        assertEquals(2, attempts)
        activeScope.cancel()
    }

    @Test
    fun `slow write survives service cancellation and duplicate stop with original snapshot`() = runTest {
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val writes = SessionEndWriteQueue(backgroundScope)
        val serviceScope = CoroutineScope(coroutineContext + SupervisorJob())
        val calls = mutableListOf<Triple<Long, Long, Long>>()
        val recorder = object : SessionStatsRecorder by SessionStatsRecorder.NoOp {
            override suspend fun endSession(
                id: Long,
                endedAt: Long,
                rxBytes: Long,
                txBytes: Long,
                durationMs: Long,
                status: SessionStatsRecorder.Status,
            ) {
                entered.complete(Unit)
                release.await()
                calls += Triple(id, rxBytes, txBytes)
            }
        }
        val controller = TunnelController()
        controller.onProbing(ru.ozero.enginescore.EngineId.WARP)
        controller.onConnecting(ru.ozero.enginescore.EngineId.WARP)
        controller.onEngineStarted(ru.ozero.enginescore.EngineId.WARP, 1080)
        controller.updateStats(TunnelStats(1, 100, 1, 200, 1_000))
        controller.updateStats(TunnelStats(3, 600, 8, 2_200, 2_000))
        val sessionId = AtomicReference(42L)
        val started = AtomicReference(1_000L)
        val receipt = requireNotNull(
            recorder.claimSessionEnd(sessionId, started, controller, SessionStatsRecorder.Status.FAILED),
        )
        serviceScope.launch { writes.submit(receipt) }
        runCurrent()
        assertTrue(entered.isCompleted)
        serviceScope.cancel()
        assertEquals(
            null,
            recorder.claimSessionEnd(sessionId, started, controller, SessionStatsRecorder.Status.DISCONNECTED),
        )
        writes.submit(receipt)
        controller.reset()
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(release.isCompleted)
        assertTrue(calls.isEmpty())
        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(Triple(42L, 2_000L, 500L)), calls)
    }

    @Test
    fun `independent session can finish while an earlier receipt awaits retry`() = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        val completed = mutableListOf<Long>()
        val firstId = 17L
        val secondId = 18L
        var firstAttempts = 0
        writes.submit(
            SessionEndReceipt(firstId) {
                firstAttempts++
                if (firstAttempts == 1) error("temporarily unavailable")
                completed += firstId
            },
        )
        runCurrent()
        writes.submit(SessionEndReceipt(firstId) { completed += firstId })
        writes.submit(SessionEndReceipt(secondId) { completed += secondId })
        runCurrent()
        assertEquals(listOf(secondId), completed)

        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf(secondId, firstId), completed)
        assertEquals(2, firstAttempts)
    }

    @Test
    fun `failed write retains snapshot for retry`() = runTest {
        val writes = SessionEndWriteQueue(backgroundScope)
        val attempts = mutableListOf<Long>()
        val recorder = object : SessionStatsRecorder by SessionStatsRecorder.NoOp {
            override suspend fun endSession(
                id: Long,
                endedAt: Long,
                rxBytes: Long,
                txBytes: Long,
                durationMs: Long,
                status: SessionStatsRecorder.Status,
            ) {
                attempts += id
                if (attempts.size == 1) error("unavailable")
            }
        }
        val receipt = requireNotNull(
            recorder.claimSessionEnd(
                AtomicReference(17L), AtomicReference(0L), TunnelController(), SessionStatsRecorder.Status.DISCONNECTED,
            ),
        )
        writes.submit(receipt)
        runCurrent()
        assertEquals(listOf(17L), attempts)
        advanceTimeBy(200)
        runCurrent()
        assertEquals(listOf(17L, 17L), attempts)
    }
}
