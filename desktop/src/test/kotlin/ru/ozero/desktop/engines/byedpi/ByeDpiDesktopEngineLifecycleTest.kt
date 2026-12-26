package ru.ozero.desktop.engines.byedpi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal class ByeDpiDesktopEngineLifecycleTest : ByeDpiEngineLifecycleFixture() {
    @Test
    fun `production SOCKS readiness probe accepts loopback no-auth handshake`() = withExecutable { executable ->
        val server = ServerSocket()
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
        }
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val engine = engine(
            executable,
            ByeDpiProcessLauncher { _, port, _ ->
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1)
                responder.start()
                process
            },
            startupTimeoutMillis = 1_000,
            portAllocator = ru.ozero.desktop.vpn.core.DesktopLoopbackPorts::allocate,
            readinessProbe = null,
        )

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
            val server = ServerSocket()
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
            }
            val process = FakeManagedProcess(terminateResults = listOf(true))
            val engine = engine(
                executable,
                ByeDpiProcessLauncher { _, port, _ ->
                    server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1)
                    responder.start()
                    process
                },
                startupTimeoutMillis = 1_000,
                portAllocator = ru.ozero.desktop.vpn.core.DesktopLoopbackPorts::allocate,
                readinessProbe = null,
            )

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
    fun `running simple mode stays owned and restart uses the selected manual command`() =
        withExecutable { executable ->
            val children = listOf(
                FakeManagedProcess(terminateResults = listOf(true)),
                FakeManagedProcess(terminateResults = listOf(true)),
            )
            val remaining = ArrayDeque(children)
            val launchedArguments = mutableListOf<List<String>>()
            val engine = engine(
                executable,
                ByeDpiProcessLauncher { _, _, arguments ->
                    launchedArguments += arguments.toList()
                    remaining.removeFirst()
                },
                isPortTaken = { false },
            )
            val simple = DesktopByeDpiSettings(
                args = "-s7 -An",
                useUiMode = true,
                uiSettings = ByeDpiUiSettings.DEFAULT.copy(maxConnections = 256),
            )
            val manual = simple.copy(useUiMode = false)
            val first = engine.start(simple.runtimeConfig())
            try {
                assertEquals(simple.effectiveArgs().split(" "), launchedArguments.single())
                assertThrows(IllegalStateException::class.java) { engine.start(manual.runtimeConfig()) }
                assertEquals(0, children.first().terminateCalls)
                assertEquals(ByeDpiDesktopEngine.State.Running(children.first().pid, first.port), engine.state())
            } finally {
                first.close()
            }
            engine.start(manual.runtimeConfig()).use { second ->
                assertEquals(listOf("-s7", "-An"), launchedArguments.last())
                assertEquals(ByeDpiDesktopEngine.State.Running(children.last().pid, second.port), engine.state())
            }
            assertEquals(1, children.first().terminateCalls)
            assertEquals(1, children.last().terminateCalls)
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
        }

    @Test
    fun `output drain failure terminates launched process and allows restart`() = withExecutable { executable ->
        val first =
            FakeManagedProcess(terminateResults = listOf(true), drainFailure = IllegalStateException("drain failed"))
        val second = FakeManagedProcess(terminateResults = listOf(true))
        val launched = ArrayDeque(listOf(first, second))
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> launched.removeFirst() })

        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, first.terminateCalls)
        assertEquals(ByeDpiDesktopEngine.State.Failed("ByeDPI failed during startup"), engine.state())
        val session = engine.start("{\"socksPort\":0}")
        assertEquals(ByeDpiDesktopEngine.State.Running(second.pid, session.port), engine.state())
        session.close()
        assertEquals(1, second.terminateCalls)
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
    fun `startup cleanup exception preserves the failure and owned process`() = withExecutable { executable ->
        val startupFailure = IllegalStateException("readiness failed")
        val cleanupFailure = java.io.IOException("cleanup blocked")
        val process = FakeManagedProcess(
            terminateResults = listOf(false, true),
            drainFailure = startupFailure,
            firstTerminateFailure = cleanupFailure,
        )
        val engine = engine(executable, launcher = ByeDpiProcessLauncher { _, _, _ -> process })
        val result = assertThrows(IllegalStateException::class.java) {
            engine.start("""{"socksPort":0}""")
        }
        assertEquals(startupFailure, result.cause)
        assertEquals(listOf(cleanupFailure), startupFailure.suppressed.toList())
        assertEquals(ByeDpiDesktopEngine.State.Failed("ByeDPI did not stop after startup failure"), engine.state())
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
        assertEquals(2, process.terminateCalls)
    }

    @Test
    fun `readiness timeout retains a process whose forced cleanup failed and allows retry`() =
        withExecutable { executable ->
            val process = FakeManagedProcess(terminateResults = listOf(false, true))
            val engine = engine(
                executable,
                launcher = ByeDpiProcessLauncher { _, _, _ -> process },
                readinessProbe = { false },
            )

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
            val engine = engine(
                executable,
                ByeDpiProcessLauncher { _, _, _ -> process },
                readinessProbe = {
                    process.exitUnexpectedly(17)
                    true
                },
            )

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
    fun `helper reader can acknowledge ByeDPI Stop after exit event`() = withExecutable { executable ->
        val response = CountDownLatch(1)
        val process = FakeManagedProcess(
            terminateResults = listOf(true),
            asyncObservation = true,
            beforeTerminate = { signal ->
                Thread({
                    signal.complete(17)
                    response.countDown()
                }, "synthetic-byedpi-broker-reader").apply { isDaemon = true }.start()
                check(response.await(1, TimeUnit.SECONDS)) { "The helper response reader was blocked by Stop" }
            },
        )
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> process })
        val session = engine.start("{\"socksPort\":0}")
        try {
            session.close()
            assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
            assertEquals(1, process.terminateCalls)
            assertEquals(0L, response.count)
        } finally {
            engine.stop()
        }
    }

    @Test
    fun `stop request precedes termination and only a spontaneous exit is logged as unexpected`() =
        withExecutable { executable ->
            val events = mutableListOf<String>()
            val stopped = FakeManagedProcess(listOf(true), beforeTerminate = { events += "terminate" })
            val exited = FakeManagedProcess(listOf(true))
            val processes = ArrayDeque(listOf(stopped, exited))
            val engine = ByeDpiDesktopEngine.forTesting(
                executable = executable,
                processLauncher = ByeDpiProcessLauncher { _, _, _ -> processes.removeFirst() },
                availabilityProvider = ::readyCapabilities,
                readinessProbe = { true },
                record = { level, message -> events += "$level $message" },
            )
            engine.start("{\"socksPort\":0}").close()
            assertEquals(listOf("INFO process stop requested", "terminate", "INFO process stop completed"), events)
            events.clear()
            engine.start("{\"socksPort\":0}")
            exited.exitUnexpectedly(17)
            assertEquals(listOf("ERROR process exit unexpected code=17"), events)
            engine.stop()
            assertEquals("INFO process cleanup requested", events[1])
            assertEquals("INFO process stop completed", events.last())
        }

    @Test
    fun `unexpected process exit retains helper lease for explicit stop`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> process })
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
        engine.start("{\"socksPort\":0}")
        oldProcess.exitUnexpectedly(17)

        val newSession = engine.start("{\"socksPort\":0}")

        assertEquals(1, oldProcess.terminateCalls)
        assertEquals(ByeDpiDesktopEngine.State.Running(newProcess.pid, newSession.port), engine.state())
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
    }

    @Test
    fun `stale session close failures do not replace the new runtime state`() = withExecutable { executable ->
        val old = FakeManagedProcess(terminateResults = listOf(true, false, true))
        val current = FakeManagedProcess(terminateResults = listOf(true))
        val queue = ArrayDeque(listOf(old, current))
        val engine = engine(executable, ByeDpiProcessLauncher { _, _, _ -> queue.removeFirst() }, 1000)
        val config = """{"socksPort":0}"""
        val stale = engine.start(config)
        old.exitUnexpectedly(1)
        engine.start(config).use { session ->
            assertThrows(IllegalStateException::class.java) { stale.close() }
            assertEquals(ByeDpiDesktopEngine.State.Running(current.pid, session.port), engine.state())
            stale.close()
            assertEquals(3, old.terminateCalls)
            assertEquals(0, current.terminateCalls)
            assertEquals(ByeDpiDesktopEngine.State.Running(current.pid, session.port), engine.state())
        }
        assertEquals(1, current.terminateCalls)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.state())
    }

    @Test
    fun `a child which exits before readiness is never probed`() = withExecutable { executable ->
        val child = FakeManagedProcess(terminateResults = listOf(true))
        child.exitUnexpectedly(7)
        val engine = engine(
            executable,
            ByeDpiProcessLauncher { _, _, _ -> child },
            startupTimeoutMillis = 1000,
            readinessProbe = { error("Unexpected probe") },
        )
        val failure = assertThrows(IllegalStateException::class.java) { engine.start("""{"socksPort":0}""") }
        assertEquals("ByeDPI exited before SOCKS readiness", failure.cause?.message)
        assertEquals(1, child.terminateCalls)
        assertEquals(ByeDpiDesktopEngine.State.Stopped, engine.stop())
    }
}

internal class ByeDpiDesktopEnginePortLifecycleTest : ByeDpiEngineLifecycleFixture() {
    @Test
    fun `automatic port selection retries a bind race exactly once`() = withExecutable { executable ->
        val process = FakeManagedProcess(terminateResults = listOf(true))
        val allocated = ArrayDeque(listOf(24_101, 24_102))
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> process },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { allocated.removeFirst() },
            isPortTaken = { it == 24_101 },
            readinessProbe = { true },
        )

        engine.start("{\"socksPort\":0}").use { session ->
            assertEquals(24_102, session.port)
        }
        assertEquals(0, allocated.size)
    }

    @Test
    fun `typed helper bind error retries on a fresh automatic port`() = withExecutable { executable ->
        var starts = 0
        val allocated = ArrayDeque(listOf(24_105, 24_106))
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                if (starts == 1) {
                    throw ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException(
                        "Порт ByeDPI уже занят", errorCode = "PORT_IN_USE",
                    )
                }
                FakeManagedProcess(terminateResults = listOf(true))
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { allocated.removeFirst() },
            isPortTaken = { false },
            readinessProbe = { true },
        )
        engine.start("{\"socksPort\":0}").use { assertEquals(24_106, it.port) }
        assertEquals(2, starts)
    }

    @Test
    fun `automatic port retries when the exited child confirms the occupied listener`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(true), bindCollision = true)
        first.exitUnexpectedly(1)
        val second = FakeManagedProcess(terminateResults = listOf(true))
        val allocated = ArrayDeque(listOf(24_110, 24_111))
        val children = ArrayDeque(listOf(first, second))
        var firstPortChecks = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> children.removeFirst() },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { allocated.removeFirst() },
            isPortTaken = { port -> port == 24_110 && ++firstPortChecks > 1 },
            readinessProbe = { true },
        )
        engine.start("{\"socksPort\":0}").use { session -> assertEquals(24_111, session.port) }
        assertEquals(1, first.terminateCalls)
        assertEquals(1, second.terminateCalls)
        assertEquals(0, allocated.size)
    }

    @Test
    fun `child bind error without a currently occupied port does not retry`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(true), bindCollision = true)
        first.exitUnexpectedly(1)
        var starts = 0
        var allocations = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                first
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = {
                allocations++
                24_112
            },
            isPortTaken = { false },
            readinessProbe = { error("Exited child cannot be ready") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, starts)
        assertEquals(1, allocations)
        assertEquals(1, first.terminateCalls)
    }

    @Test
    fun `fixed user port is never replaced after a confirmed child bind collision`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(true), bindCollision = true)
        first.exitUnexpectedly(1)
        var starts = 0
        var checks = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                first
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { error("Fixed ports must never allocate a replacement") },
            isPortTaken = { ++checks > 1 },
            readinessProbe = { error("Exited child cannot be ready") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":24114}") }
        assertEquals(1, starts)
        assertEquals(2, checks)
        assertEquals(1, first.terminateCalls)
    }

    @Test
    fun `unresolved child cleanup never retries a reported bind failure`() = withExecutable { executable ->
        val first = FakeManagedProcess(terminateResults = listOf(false, true), bindCollision = true)
        first.exitUnexpectedly(1)
        var starts = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                starts++
                first
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = { 24_113 },
            isPortTaken = { false },
            readinessProbe = { error("Exited child cannot be ready") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, starts)
        assertEquals(1, first.terminateCalls)
        engine.stop()
        assertEquals(2, first.terminateCalls)
    }

    @Test
    fun `automatic port selection does not retry a failure when port is free`() = withExecutable { executable ->
        var launches = 0
        var allocated = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ ->
                launches++
                throw IllegalStateException("ordinary failure")
            },
            availabilityProvider = { readyCapabilities() },
            portAllocator = {
                allocated++
                24_103
            },
            isPortTaken = { false },
            readinessProbe = { true },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, launches)
        assertEquals(1, allocated)
    }

    @Test
    fun `an unrelated early exit does not retry even if the port becomes occupied`() = withExecutable { executable ->
        val child = FakeManagedProcess(terminateResults = listOf(true))
        child.exitUnexpectedly(7)
        var allocations = 0
        var checks = 0
        val engine = ByeDpiDesktopEngine.forTesting(
            executable = executable,
            processLauncher = ByeDpiProcessLauncher { _, _, _ -> child },
            availabilityProvider = { readyCapabilities() },
            portAllocator = {
                allocations++
                24_104
            },
            isPortTaken = {
                checks++
                checks > 1
            },
            readinessProbe = { error("Exited process must not be probed") },
        )
        assertThrows(IllegalStateException::class.java) { engine.start("{\"socksPort\":0}") }
        assertEquals(1, allocations)
        assertEquals(1, child.terminateCalls)
    }
}

internal abstract class ByeDpiEngineLifecycleFixture {
    protected fun engine(
        executable: Path,
        launcher: ByeDpiProcessLauncher,
        startupTimeoutMillis: Long = 1,
        readinessProbe: ((Int) -> Boolean)? = { true },
        portAllocator: () -> Int = { 24_001 },
        isPortTaken: ((Int) -> Boolean)? = null,
    ) = ByeDpiDesktopEngine.forTesting(
        executable = executable,
        startupTimeoutMillis = startupTimeoutMillis,
        shutdownTimeoutMillis = 1,
        processLauncher = launcher,
        availabilityProvider = {
            ByeDpiDesktopCapabilities(
                runtimePlatformSupported = true,
                localSocksSupported = true,
                fullTunnelRoutingSupported = true,
                reason = "ready",
            )
        },
        portAllocator = portAllocator,
        isPortTaken = isPortTaken,
        readinessProbe = readinessProbe,
    )

    protected fun readyCapabilities() = ByeDpiDesktopCapabilities(
        runtimePlatformSupported = true,
        localSocksSupported = true,
        fullTunnelRoutingSupported = true,
        reason = "ready",
    )

    protected fun withExecutable(block: (Path) -> Unit) {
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

    protected class FakeManagedProcess(
        private val terminateResults: List<Boolean>,
        private val signalOnTerminate: Boolean = true,
        private val drainFailure: Throwable? = null,
        private val firstTerminateFailure: Throwable? = null,
        private val asyncObservation: Boolean = false,
        private val beforeTerminate: (CompletableFuture<Int>) -> Unit = {},
        private val bindCollision: Boolean = false,
    ) : ByeDpiManagedProcess {
        override val pid: Long = 42
        override val exitSignal = CompletableFuture<Int>()
        private var alive = true
        var terminateCalls = 0
            private set

        override fun isAlive(): Boolean = alive

        override fun observeExit(action: (Int?, Throwable?) -> Unit) {
            if (asyncObservation) {
                exitSignal.whenCompleteAsync { code, failure -> action(code, failure) }
            } else {
                super.observeExit(action)
            }
        }

        override fun drainOutputWithoutLogging() {
            drainFailure?.let { throw it }
        }

        override fun reportedLocalBindCollision(): Boolean = bindCollision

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
            if (terminateCalls == 1) firstTerminateFailure?.let { throw it }
            val stopped = terminateResults.getOrElse(terminateCalls - 1) { false }
            if (stopped) {
                beforeTerminate(exitSignal)
                alive = false
                if (signalOnTerminate) exitSignal.complete(0)
            }
            return stopped
        }
    }
}
