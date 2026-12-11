package ru.ozero.enginebyedpi

import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.runs
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.ProbeResult
import ru.ozero.enginescore.StartResult
import java.io.IOException
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

@ResourceLock("ByeDpiProxy.Companion")
@OptIn(ExperimentalCoroutinesApi::class)
class ByeDpiReadinessRecoveryTest {
    private val proxy = mockk<ByeDpiProxyContract>(relaxed = true)

    @BeforeEach
    fun loadLibrary() {
        mockkObject(ByeDpiProxy.Companion)
        every { ByeDpiProxy.loadOnce() } just runs
        every { ByeDpiProxy.libraryLoaded } returns true
    }

    @AfterEach
    fun restoreLibrary() {
        unmockkObject(ByeDpiProxy.Companion)
    }

    @Test
    fun `readiness timeout cancels a queued native launch even when both cleanup calls throw`() = runTest {
        val lane = QueuedDispatcher()
        every { proxy.stopProxy() } throws IOException("stop failed")
        every { proxy.forceClose() } throws IOException("close failed")
        val engine = ByeDpiEngine(
            proxy,
            socksProbe = { _, _, _ -> throw IOException("not ready") },
            portFreeChecker = { true },
            readyTotalTimeoutMs = 250,
            testDispatcherOverride = lane,
        )

        val result = engine.start(EngineConfig.ByeDpi(socksPort = 18901))
        lane.drain()

        assertIs<StartResult.Failure>(result)
        assertEquals(250L + ByeDpiEngine.STOP_GRACE_MS, testScheduler.currentTime)
        verify(exactly = 1) { proxy.stopProxy() }
        verify(exactly = 1) { proxy.forceClose() }
        verify(exactly = 0) { proxy.startProxy(any()) }
        assertIs<ProbeResult.Failure>(engine.probe())
        Unit
    }

    @Test
    fun `JNI cancellation while checking readiness never becomes a successful connection`() = runTest {
        every { proxy.startProxy(any()) } throws CancellationException("native cancelled")
        val engine = ByeDpiEngine(
            proxy,
            socksProbe = { _, _, _ -> throw IOException("no listener") },
            portFreeChecker = { true },
            readyTotalTimeoutMs = 250,
            testDispatcherOverride = StandardTestDispatcher(testScheduler),
        )

        val result = engine.start(EngineConfig.ByeDpi(socksPort = 18902))

        assertIs<StartResult.Failure>(result)
        verify(exactly = 1) { proxy.startProxy(any()) }
        verify(exactly = 1) { proxy.forceClose() }
        assertEquals(250L, testScheduler.currentTime)
    }

    @Test
    fun `live proxy probe reports refusal propagates cancellation and recovers without restart`() = runTest {
        val lane = QueuedDispatcher()
        var probes = 0
        val engine = ByeDpiEngine(
            proxy,
            socksProbe = { _, _, _ ->
                when (++probes) {
                    1 -> 2L
                    2 -> throw IOException("refused")
                    3 -> throw CancellationException("cancelled")
                    else -> 9L
                }
            },
            portFreeChecker = { true },
            testDispatcherOverride = lane,
        )
        try {
            assertEquals(StartResult.Success(18903), engine.start(EngineConfig.ByeDpi(socksPort = 18903)))
            assertEquals(ProbeResult.Failure("connection refused"), engine.probe())
            assertFailsWith<CancellationException> { engine.probe() }
            assertEquals(ProbeResult.Success(9), engine.probe())
        } finally {
            lane.drain()
            engine.stop()
        }
        assertTrue(engine.probe() is ProbeResult.Failure)
        verify(exactly = 1) { proxy.startProxy(any()) }
    }

    @Test
    fun `caller cancellation during readiness escapes immediately without a retry`() = runTest {
        val lane = QueuedDispatcher()
        val engine = ByeDpiEngine(
            proxy,
            socksProbe = { _, _, _ -> throw CancellationException("stop requested") },
            portFreeChecker = { true },
            testDispatcherOverride = lane,
        )
        try {
            val error = assertFailsWith<CancellationException> {
                engine.start(EngineConfig.ByeDpi(socksPort = 18904))
            }
            assertEquals("stop requested", error.message)
            assertEquals(0L, testScheduler.currentTime)
        } finally {
            lane.drain()
            engine.stop()
        }
        assertTrue(engine.probe() is ProbeResult.Failure)
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) queue.removeFirst().run()
        }
    }
}
