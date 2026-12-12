package ru.ozero.engineopera

import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.StartResult

class OperaLifecycleRecoveryTest {
    @Test
    fun `cancellation without cleanup handlers still releases lifecycle lock`() = runTest {
        val lifecycle = OperaLifecycle()
        val failure = CancellationException("operation cancelled")
        fun assertOriginalCancellation(actual: CancellationException) {
            // Coroutine stack-trace recovery may propagate a copy with the original as its cause.
            assertEquals(failure.message, actual.message)
            assertTrue(generateSequence<Throwable>(actual) { it.cause }.any { it === failure })
        }
        assertOriginalCancellation(assertFailsWith<CancellationException> { lifecycle.run(false) { throw failure } })
        assertOriginalCancellation(assertFailsWith<CancellationException> { lifecycle.attach(false) { throw failure } })
        assertTrue(lifecycle.run(false) { true })
    }

    @Test
    fun `retry on IO replaces failed route and stops both processes`() = runBlocking(Dispatchers.IO) {
        val attempts = mutableListOf<Boolean>()
        val stops = mutableListOf<Int>()
        val runtime = OperaProxyRuntime(
            launcher = OperaProxyLauncher { config, port ->
                attempts.add(config.alternateBootstrap)
                object : OperaProxyProcess {
                    override val alive get() = port !in stops
                    override fun stop() {
                        stops.add(port)
                    }
                }
            },
            routedProbe = { port ->
                if (port == 12000) throw IOException("offline")
                10L
            },
            timeoutMs = 500L,
            retryDelayMs = 1000L,
            allocatePort = { 12000 + attempts.size },
        )
        try {
            assertEquals(StartResult.Success(12001), runtime.start(OperaProxyConfig()))
            assertEquals(listOf(false, true), attempts)
            assertEquals(listOf(12000), stops)
        } finally {
            runtime.stop()
        }
        assertEquals(listOf(12000, 12001), stops)
    }

    @Test
    fun `exit after route check prevents publishing ready endpoint`() = runTest {
        var checked = false
        var stopped = false
        val process = object : OperaProxyProcess {
            private var checksAfterProbe = 0
            override val alive get() = !checked || ++checksAfterProbe == 1
            override fun stop() {
                stopped = true
            }
        }
        val runtime = OperaProxyRuntime(OperaProxyLauncher { _, _ -> process }, { 1L }, { 12000 })
        val result = runtime.start(OperaProxyConfig()) { checked = true }
        assertEquals(StartResult.Failure("opera process exited before readiness"), result)
        assertTrue(stopped)
    }

    @Test
    fun `stop queued during final liveness check wins before ready port publication`() = runTest {
        lateinit var runtime: OperaProxyRuntime
        lateinit var stopping: Job
        var routeChecked = false
        var stops = 0
        val process = object : OperaProxyProcess {
            override val alive: Boolean
                get() {
                    if (routeChecked) {
                        routeChecked = false
                        // Queue the stop while isCurrent still holds the session mutex.
                        stopping = launch(start = CoroutineStart.UNDISPATCHED) { runtime.stop() }
                    }
                    return stops == 0
                }

            override fun stop() {
                stops++
            }
        }
        runtime = OperaProxyRuntime(OperaProxyLauncher { _, _ -> process }, { 1L }, { 12000 })
        val result = runtime.start(OperaProxyConfig()) { routeChecked = true }
        stopping.join()
        assertEquals(StartResult.Failure("opera startup interrupted"), result)
        assertEquals(1, stops)
        assertEquals(ru.ozero.enginescore.ProbeResult.Failure("opera process unavailable"), runtime.probe())
    }
}
