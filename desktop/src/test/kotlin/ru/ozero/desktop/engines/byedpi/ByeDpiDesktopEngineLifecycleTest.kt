package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicReference

class ByeDpiDesktopEngineLifecycleTest {
    @Test
    fun `production SOCKS readiness probe accepts loopback no-auth handshake`() = withExecutable { executable ->
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val greeting = AtomicReference<ByteArray>()
        val responder = Thread {
            server.accept().use { socket ->
                socket.soTimeout = 1_000
                greeting.set(socket.getInputStream().readNBytes(3))
                socket.getOutputStream().write(byteArrayOf(5, 0))
                socket.getOutputStream().flush()
            }
        }.apply {
            isDaemon = true
            start()
        }
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val engine = engine(
            executable,
            ByeDpiProcessLauncher { _, _, _ -> process },
            startupTimeoutMillis = 1_000,
        ).also { it.portAllocator = { server.localPort } }

        try {
            val session = engine.start("{\"socksPort\":0}")
            assertEquals(ByeDpiDesktopEngine.State.Running(process.pid, server.localPort), engine.state())
            responder.join(1_000)
            assertEquals(false, responder.isAlive)
            assertArrayEquals(byteArrayOf(5, 1, 0), greeting.get())
            session.close()
        } finally {
            engine.stop()
            server.close()
        }
    }

    @Test
    fun `production SOCKS readiness probe rejects unsupported authentication reply`() =
        withExecutable { executable ->
            val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
            val greeting = AtomicReference<ByteArray>()
            val responder = Thread {
                server.accept().use { socket ->
                    socket.soTimeout = 1_000
                    greeting.set(socket.getInputStream().readNBytes(3))
                    socket.getOutputStream().write(byteArrayOf(5, 2))
                    socket.getOutputStream().flush()
                }
            }.apply {
                isDaemon = true
                start()
            }
            val process = FakeManagedProcess(terminateResults = listOf(true))
            val engine = engine(
                executable,
                ByeDpiProcessLauncher { _, _, _ -> process },
                startupTimeoutMillis = 1_000,
            ).also { it.portAllocator = { server.localPort } }

            try {
                assertThrows(IllegalStateException::class.java) {
                    engine.start("{\"socksPort\":0}")
                }
                assertEquals(
                    "ByeDPI failed during startup",
                    (engine.state() as ByeDpiDesktopEngine.State.Failed).reason,
                )
                responder.join(1_000)
                assertEquals(false, responder.isAlive)
                assertArrayEquals(byteArrayOf(5, 1, 0), greeting.get())
                assertEquals(1, process.terminateCalls)
            } finally {
                engine.stop()
                server.close()
            }
        }

    @Test
    fun `launcher failure has a stable failed state`() = withExecutable { executable ->
        val engine = engine(
            executable,
            launcher = ByeDpiProcessLauncher { _, _, _ ->
                throw IllegalStateException("private launcher details")
            }
        )

        assertThrows(IllegalStateException::class.java) {
            engine.start("{\"socksPort\":0}")
        }
        assertEquals(
            ByeDpiDesktopEngine.State.Failed("ByeDPI process could not be started"),
            engine.state(),
        )
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
    }

    @Test
    fun `launcher cleanup failure remains owned and can be retried`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val engine = engine(
            executable,
            launcher = ByeDpiProcessLauncher { _, _, _ ->
                throw ByeDpiLaunchException(
                    "cleanup is pending",
                    IllegalStateException("startup failed"),
                    process,
                )
            },
        )

        assertThrows(IllegalStateException::class.java) {
            engine.start("{\"socksPort\":0}")
        }
        assertEquals(
            ByeDpiDesktopEngine.State.Failed("ByeDPI startup failed; lease cleanup must be retried"),
            engine.state(),
        )

        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
        assertEquals(1, process.terminateCalls)
    }

    @Test
    fun `readiness timeout retains a process whose forced cleanup failed and allows retry`() =
        withExecutable { executable ->
            val process = FakeManagedProcess(terminateResults = listOf(false, true))
            val engine = engine(executable, launcher = ByeDpiProcessLauncher { _, _, _ -> process })
                .also { it.readinessProbe = { false } }

            assertThrows(IllegalStateException::class.java) {
                engine.start("{\"socksPort\":0}")
            }
            assertEquals(
                ByeDpiDesktopEngine.State.Failed("ByeDPI did not stop after startup failure"),
                engine.state(),
            )

            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
            assertEquals(2, process.terminateCalls)
        }

    @Test
    fun `process exit between readiness probe and running transition is cleaned up`() =
        withExecutable { executable ->
            val process = FakeManagedProcess(terminateResults = listOf(true))
            val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> process })
                .also {
                    it.readinessProbe = {
                        process.exitUnexpectedly(17)
                        true
                    }
                }

            val failure = assertThrows(IllegalStateException::class.java) {
                engine.start("{\"socksPort\":0}")
            }

            assertEquals("ByeDPI exited during startup", failure.message)
            assertEquals(ByeDpiDesktopEngine.State.Failed("ByeDPI failed during startup"), engine.state())
            assertEquals(1, process.terminateCalls)
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
        }

    @Test
    fun `a second start is rejected while the current process is alive`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> process })
            .also { it.readinessProbe = { true } }
        val session = engine.start("{\"socksPort\":0}")

        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start("{\"socksPort\":0}")
        }

        assertEquals("ByeDPI is already running", failure.message)
        assertEquals(0, process.terminateCalls)
        session.close()
    }

    @Test
    fun `failed forced stop remains retryable and does not report stopped`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(false, true))
        val engine = engine(executable, launcher = ByeDpiProcessLauncher { _, _, _ -> process })
            .also { it.readinessProbe = { true } }
        val session = engine.start("{\"socksPort\":0}")

        assertThrows(IllegalStateException::class.java) { session.close() }
        assertEquals(
            ByeDpiDesktopEngine.State.Failed("ByeDPI process did not stop"),
            engine.state(),
        )

        session.close()
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
        assertEquals(2, process.terminateCalls)
    }

    @Test
    fun `unexpected process exit retains helper lease for explicit stop`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> process })
            .also { it.readinessProbe = { true } }
        engine.start("{\"socksPort\":0}")

        process.exitUnexpectedly(17)

        assertEquals(ByeDpiDesktopEngine.State.Failed("ByeDPI process exited (exit 17)"), engine.state())
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
        assertEquals(1, process.terminateCalls)
    }

    @Test
    fun `exceptional process exit retains the lease and reports unavailable exit status`() =
        withExecutable { executable ->
            val process = FakeManagedProcess(terminateResults = listOf(true))
            val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> process })
                .also { it.readinessProbe = { true } }
            engine.start("{\"socksPort\":0}")

            process.exitUnexpectedly(IllegalStateException("exit observation failed"))

            assertEquals(
                ByeDpiDesktopEngine.State.Failed("ByeDPI process exit could not be observed"),
                engine.state(),
            )
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
            assertEquals(1, process.terminateCalls)
        }

    @Test
    fun `late exit signal from a replaced process does not fail the current session`() =
        withExecutable { executable ->
            val oldProcess = FakeManagedProcess(terminateResults = listOf(true), signalOnTerminate = false)
            val currentProcess = FakeManagedProcess(terminateResults = listOf(true))
            val processes = ArrayDeque(listOf(oldProcess, currentProcess))
            val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> processes.removeFirst() })
                .also { it.readinessProbe = { true } }

            engine.start("{\"socksPort\":0}").close()
            val currentSession = engine.start("{\"socksPort\":0}")
            oldProcess.exitUnexpectedly(IllegalStateException("late exit"))

            assertEquals(
                ByeDpiDesktopEngine.State.Running(currentProcess.pid, currentSession.port),
                engine.state(),
            )
            currentSession.close()
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
        }

    @Test
    fun `reconnect after unexpected exit cleans the old helper lease first`() = withExecutable { executable ->
        val oldProcess = FakeManagedProcess(terminateResults = listOf(true))
        val newProcess = FakeManagedProcess(terminateResults = listOf(true))
        val processes = ArrayDeque(listOf(oldProcess, newProcess))
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> processes.removeFirst() })
            .also { it.readinessProbe = { true } }
        engine.start("{\"socksPort\":0}")
        oldProcess.exitUnexpectedly(17)

        val newSession = engine.start("{\"socksPort\":0}")

        assertEquals(1, oldProcess.terminateCalls)
        assertEquals(ByeDpiDesktopEngine.State.Running(newProcess.pid, newSession.port), engine.state())
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
    }

    private fun engine(
        executable: Path,
        launcher: ByeDpiProcessLauncher,
        startupTimeoutMillis: Long = 1,
    ) = ByeDpiDesktopEngine(
        executable = executable,
        startupTimeoutMillis = startupTimeoutMillis,
        shutdownTimeoutMillis = 1,
    ).also {
        it.processLauncher = launcher
        it.availabilityProvider = {
            ByeDpiDesktopCapabilities(
                runtimePlatformSupported = true,
                localSocksSupported = true,
                fullTunnelRoutingSupported = true,
                reason = "ready",
            )
        }
        it.portAllocator = { 24_001 }
    }

    private fun withExecutable(block: (Path) -> Unit) {
        val executable = Files.createTempFile("ozero-byedpi-test-", "runtime")
        try {
            if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
                Files.setPosixFilePermissions(
                    executable,
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
                )
            }
            block(executable)
        } finally {
            Files.deleteIfExists(executable)
        }
    }

    private class FakeManagedProcess(
        private val terminateResults: List<Boolean>,
        private val signalOnTerminate: Boolean = true,
    ) : ByeDpiManagedProcess {
        override val pid: Long = 42
        override val exitSignal = CompletableFuture<Int>()
        private var alive = true
        var terminateCalls = 0
            private set

        override fun isAlive(): Boolean = alive
        override fun drainOutputWithoutLogging() = Unit

        fun exitUnexpectedly(exitCode: Int) {
            alive = false
            exitSignal.complete(exitCode)
        }

        fun exitUnexpectedly(failure: Throwable) {
            alive = false
            exitSignal.completeExceptionally(failure)
        }

        override fun terminate(timeoutMillis: Long): Boolean {
            terminateCalls++
            val stopped = terminateResults.getOrElse(terminateCalls - 1) { false }
            if (stopped) {
                alive = false
                if (signalOnTerminate) exitSignal.complete(0)
            }
            return stopped
        }
    }
}
