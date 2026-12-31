package ru.ozero.app.ui.settings.engines.singbox

import io.mockk.coEvery
import io.mockk.mockk
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import ru.ozero.singboxroom.dao.ProxyProfileDao
import ru.ozero.singboxroom.dao.SubscriptionGroupDao
import ru.ozero.singboxroom.entity.ProxyProfile
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SingboxProbeCancellationRaceTest {
    @Test
    fun replacementRejectsCallbacksWhilePreviousCleanupHoldsMutex() = runTest {
        val groups = mockk<SubscriptionGroupDao>()
        val profiles = mockk<ProxyProfileDao>()
        val service = mockk<SingboxProbeService>()
        val row = ProxyProfile(1L, 1L, "one", byteArrayOf(), 0)
        coEvery { profiles.countByGroupId(any()) } returns 1
        coEvery { profiles.getByGroupId(1L) } returns listOf(row)
        coEvery { profiles.getByGroupId(2L) } returns emptyList()
        coEvery { profiles.getByGroupIdLimited(any(), any()) } returns emptyList()
        val cleanupStarted = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        lateinit var progress: (Long, Boolean) -> Unit
        coEvery { service.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
            progress = arg(1)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanupStarted.complete(Unit)
                    releaseCleanup.await()
                }
            }
        }
        val state = MutableStateFlow(SingboxSettingsUiState())
        val controller = SingboxSettingsProbes(this, state, groups, profiles, service)
        controller.onPing(1L)
        runCurrent()
        controller.onPing(2L)
        runCurrent()
        cleanupStarted.await()
        val before = state.value
        try {
            progress(1L, true)
            assertEquals(before, state.value)
        } finally {
            releaseCleanup.complete(Unit)
            controller.cancel()
        }
    }

    @Test
    fun cancellationDoesNotRestoreOldSpinner() = runBlocking {
        val rows = (1L..2000L).map { ProxyProfile(it, 1, "Row $it", byteArrayOf(), 0) }
        val groups = mockk<SubscriptionGroupDao>()
        val profiles = mockk<ProxyProfileDao>()
        val service = mockk<SingboxProbeService>()
        coEvery { profiles.countByGroupId(1L) } returns rows.size
        coEvery { profiles.getByGroupId(1L) } returns rows
        coEvery { profiles.getByGroupIdLimited(1L, any()) } returns rows
        val state = MutableStateFlow(SingboxSettingsUiState())
        val controller = SingboxSettingsProbes(this, state, groups, profiles, service)
        var staleAfterClear = 0
        var staleAfterCleanup = 0
        repeat(80) { round ->
            val callbacks = CallbackRound(rows.drop((round % 40) * 50).take(10))
            coEvery { service.probeAndAutoSelect(any(), any(), any(), false) } coAnswers {
                callbacks.run(arg(1), arg(2))
            }
            controller.onPing(1L)
            callbacks.startWorkers()
            callbacks.awaitFirstTesting(state)
            controller.cancel()
            callbacks.awaitWorkersDone()
            if (state.value.testingProfileIds.isNotEmpty()) staleAfterClear++
            assertTrue(state.value.isPinging.isEmpty())
            assertTrue(state.value.pendingProfileIds.isEmpty())
            callbacks.awaitCleanup()
            if (state.value.testingProfileIds.isNotEmpty()) staleAfterCleanup++
            // Next rounds each create a new real generation.
        }
        println("rounds=80 staleAfterClear=$staleAfterClear staleAfterCleanup=$staleAfterCleanup")
        assertEquals(0, staleAfterClear, "Cancelled rows must not regain a testing indicator")
        assertEquals(0, staleAfterCleanup, "Late cleanup must preserve cleared testing state")
    }

    // The production batch dispatches up to ten callbacks concurrently on IO.
    // This controlled transport only supplies those callbacks; state and jobs are real.
    private class CallbackRound(private val batch: List<ProxyProfile>) {
        private val ready = CompletableDeferred<Unit>()
        private val workersReady = CountDownLatch(batch.size)
        private val start = CountDownLatch(1)
        private val workersDone = CountDownLatch(batch.size)
        private val cleaned = CompletableDeferred<Unit>()

        suspend fun run(progress: (Long, Boolean) -> Unit, complete: (Long) -> Unit): Unit = try {
            runWorkers(progress)
        } finally {
            batch.forEach { row ->
                progress(row.id, false)
                complete(row.id)
            }
            cleaned.complete(Unit)
        }

        private suspend fun runWorkers(progress: (Long, Boolean) -> Unit): Unit = coroutineScope {
            val workers = batch.map { row ->
                async(Dispatchers.IO) { startWorker(row.id, progress) }
            }
            ready.complete(Unit)
            workers.awaitAll()
            // A real probe suspends while performing its work.
            awaitCancellation()
        }

        private fun startWorker(profileId: Long, progress: (Long, Boolean) -> Unit) {
            workersReady.countDown()
            try {
                check(start.await(3, TimeUnit.SECONDS))
                progress(profileId, true)
            } finally {
                workersDone.countDown()
            }
        }

        suspend fun startWorkers() {
            withTimeout(3000) { ready.await() }
            assertTrue(workersReady.await(3, TimeUnit.SECONDS))
            start.countDown()
        }

        fun awaitFirstTesting(state: MutableStateFlow<SingboxSettingsUiState>) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (state.value.testingProfileIds.isEmpty() && System.nanoTime() < deadline) Thread.yield()
            assertTrue(state.value.testingProfileIds.isNotEmpty())
        }

        fun awaitWorkersDone() {
            assertTrue(workersDone.await(3, TimeUnit.SECONDS))
        }

        suspend fun awaitCleanup() {
            withTimeout(3000) { cleaned.await() }
        }
    }
}
