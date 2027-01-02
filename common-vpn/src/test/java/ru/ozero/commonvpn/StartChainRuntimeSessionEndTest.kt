package ru.ozero.commonvpn

import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class StartChainRuntimeSessionEndTest {
    @Test
    fun `failed session retirement waits for storage and retries the captured session`() = runTest {
        val attempts = mutableListOf<Pair<Long, SessionStatsRecorder.Status>>()
        val terminalTimes = mutableListOf<Pair<Long, Long>>()
        val recorder = object : SessionStatsRecorder by SessionStatsRecorder.NoOp {
            override suspend fun endSession(
                id: Long,
                endedAt: Long,
                rxBytes: Long,
                txBytes: Long,
                durationMs: Long,
                status: SessionStatsRecorder.Status,
            ) {
                attempts += id to status
                terminalTimes += endedAt to durationMs
                if (attempts.size == 1) error("storage unavailable")
            }
        }
        val deps = mockk<StartSequenceCollaborators>(relaxed = true)
        every { deps.sessionStatsRecorder } returns recorder
        every { deps.tunnelController } returns TunnelController()
        val state = unmeasuredSessionState()
        val runtime = StartChainRuntime(deps, state, mockk(relaxed = true), {})

        val job = launch { runtime.retireFailedSession() }
        runCurrent()
        assertEquals(-1L, state.sessionIdRef.get())
        assertFalse(job.isCompleted)
        assertEquals(listOf(42L to SessionStatsRecorder.Status.FAILED), attempts)
        advanceTimeBy(200)
        runCurrent()
        assertTrue(job.isCompleted)
        assertEquals(
            listOf(42L to SessionStatsRecorder.Status.FAILED, 42L to SessionStatsRecorder.Status.FAILED),
            attempts,
        )
        assertEquals(terminalTimes.first(), terminalTimes.last())
        assertEquals(0L, terminalTimes.last().second)
    }

    @Test
    fun `failed session retirement waits for a slow successful write`() = runTest {
        val release = CompletableDeferred<Unit>()
        val recorder = object : SessionStatsRecorder by SessionStatsRecorder.NoOp {
            override suspend fun endSession(
                id: Long,
                endedAt: Long,
                rxBytes: Long,
                txBytes: Long,
                durationMs: Long,
                status: SessionStatsRecorder.Status,
            ) {
                release.await()
            }
        }
        val deps = mockk<StartSequenceCollaborators>(relaxed = true)
        every { deps.sessionStatsRecorder } returns recorder
        every { deps.tunnelController } returns TunnelController()
        val state = unmeasuredSessionState()
        val runtime = StartChainRuntime(deps, state, mockk(relaxed = true), {})
        val job = launch { runtime.retireFailedSession() }
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertFalse(job.isCompleted)
        release.complete(Unit)
        runCurrent()
        assertTrue(job.isCompleted)
    }

    private fun unmeasuredSessionState(): StartSequenceState {
        val state = mockk<StartSequenceState>()
        every { state.sessionIdRef } returns AtomicReference(42L)
        every { state.sessionStartMsRef } returns AtomicReference(0L)
        every { state.elapsedAnchorRef } returns AtomicReference(null)
        return state
    }
}
