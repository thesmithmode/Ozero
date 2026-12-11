package ru.ozero.enginemasterdns

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path

@OptIn(ExperimentalCoroutinesApi::class)
class MasterDnsClientServiceReadinessFailureMatrixTest {

    @Test
    fun `readiness failure without message uses timeout fallback`(@TempDir tmp: Path) = runTest {
        val service = makeService(
            tmp = tmp,
            process = FakeProcess(),
            dispatcher = StandardTestDispatcher(testScheduler),
            probe = { throw RuntimeException(null as String?) },
        )

        service.start(runtime(timeoutMs = 5, pollMs = 1))

        val state = service.state.first { it is MasterDnsClientState.Error }

        assertEquals("masterdns payload probe failed: timeout", (state as MasterDnsClientState.Error).message)
        service.stop()
    }

    @Test
    fun `process exit during readiness retry reports early exit and stops polling`(@TempDir tmp: Path) = runTest {
        val process = FakeProcess()
        var attempts = 0
        val service = makeService(
            tmp = tmp,
            process = process,
            dispatcher = StandardTestDispatcher(testScheduler),
            probe = {
                attempts++
                process.alive = false
                throw IllegalStateException("connection refused")
            },
        )

        service.start(runtime(timeoutMs = 100, pollMs = 1))

        val state = service.state.first { it is MasterDnsClientState.Error }

        assertEquals("masterdns exited before payload readiness", (state as MasterDnsClientState.Error).message)
        assertEquals(1, attempts)
        assertTrue(process.destroyed)
        service.stop()
    }

    @Test
    fun `stop cancels a suspended readiness probe without retrying`(@TempDir tmp: Path) = runTest {
        val process = FakeProcess()
        var attempts = 0
        var cancelled = false
        val service = makeService(
            tmp = tmp,
            process = process,
            dispatcher = StandardTestDispatcher(testScheduler),
            probe = {
                attempts++
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            },
        )

        service.start(runtime(timeoutMs = 100, pollMs = 1))
        testScheduler.advanceTimeBy(2)
        assertEquals(1, attempts)
        service.stop()
        testScheduler.advanceUntilIdle()

        assertTrue(cancelled)
        assertTrue(process.destroyed)
        assertEquals(1, attempts)
        assertEquals(MasterDnsClientState.Idle, service.state.value)
    }

    private fun runtime(timeoutMs: Long, pollMs: Long) = MasterDnsRuntimeConfig(
        configToml = "DOMAINS = []",
        resolvers = emptyList(),
        socksPort = 18000,
        readinessTimeoutMs = timeoutMs,
        readinessPollIntervalMs = pollMs,
    )

    private fun makeService(
        tmp: Path,
        process: FakeProcess,
        dispatcher: CoroutineDispatcher,
        probe: suspend (MasterDnsRuntimeConfig) -> Unit,
    ) = MasterDnsClientService(
        workDirProvider = { File(tmp.toFile(), "masterdns") },
        wrapperFactory = {
            object : MasterDnsClientWrapperContract {
                override val binary = File("fake-masterdns-client")
                override fun startClient(configPath: String, resolversPath: String, logPath: String?) = process
            }
        },
        writer = MasterDnsConfigWriter(File(tmp.toFile(), "masterdns")),
        startupCheckMs = 1,
        readinessProbe = probe,
        ioDispatcher = dispatcher,
    )

    private class FakeProcess : Process() {
        var alive = true
        var destroyed = false
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() {
            destroyed = true
        }
        override fun destroyForcibly(): Process {
            destroyed = true
            return this
        }
        override fun isAlive(): Boolean = alive && !destroyed
    }
}
