package ru.ozero.engineopera

import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.enginescore.StartResult

class OperaLifecycleRecoveryTest {
    @Test
    fun `cancellation without cleanup handlers still releases lifecycle lock`() = runTest {
        val lifecycle = OperaLifecycle()
        val failure = CancellationException("operation cancelled")
        assertEquals(failure, assertFailsWith<CancellationException> { lifecycle.run(false) { throw failure } })
        assertEquals(failure, assertFailsWith<CancellationException> { lifecycle.attach(false) { throw failure } })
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
}
