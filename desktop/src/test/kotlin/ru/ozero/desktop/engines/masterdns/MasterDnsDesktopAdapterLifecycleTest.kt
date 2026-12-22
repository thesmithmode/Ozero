package ru.ozero.desktop.engines.masterdns

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

internal class MasterDnsDesktopAdapterLifecycleTest : MasterDnsReadinessContract() {
    @Test
    fun `numeric readiness targets use SOCKS address types without proxy DNS`() {
        val targets = mapOf(
            "192.0.2.1" to (byteArrayOf(1, 192.toByte(), 0, 2, 1)),
            "2001:db8::1" to (byteArrayOf(4) + InetAddress.getByName("2001:db8::1").address),
        )
        targets.forEach { (host, address) ->
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                server.soTimeout = 5_000
                val responder = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        val output = socket.getOutputStream()
                        assertTrue(input.readNBytes(3).contentEquals(byteArrayOf(5, 1, 0)))
                        output.write(byteArrayOf(5, 0))
                        val request = byteArrayOf(5, 1, 0) + address + byteArrayOf(1, -69)
                        assertTrue(input.readNBytes(request.size).contentEquals(request))
                        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 80))
                    }
                }
                val child = FakeProcess(true)
                MasterDnsDesktopAdapter(
                    executable = prepareExecutable(),
                    privateWorkRoot = directory.resolve("sessions"),
                    readinessHost = host,
                    processLauncher = { _, _, _, _ -> child },
                    engineLog = { _, _, _ -> },
                ).use { adapter ->
                    val state = adapter.start(config().copy(socksPort = server.localPort))
                    assertTrue(state is MasterDnsDesktopState.Running)
                }
                responder.get(5, TimeUnit.SECONDS)
                assertFalse(child.isAlive)
            }
        }
    }

    @Test
    fun `failed force stop keeps workspace and retries ownership before restart`() {
        val root = directory.resolve("sessions")
        val child = object : FakeProcess(false) {
            private var attempts = 0
            override fun destroyForcibly(): Process {
                if (++attempts == 1) return this
                return super.destroyForcibly()
            }
        }
        val adapter = createAdapter(
            root,
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> true },
        )
        assertTrue(adapter.start(config()) is MasterDnsDesktopState.Running)
        assertThrows(IllegalStateException::class.java) { adapter.stop() }
        assertTrue(child.isAlive)
        assertTrue(Files.list(root).use { it.findAny().isPresent })
        adapter.stop()
        assertFalse(child.isAlive)
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `oversized SOCKS target fails readiness without publishing a session`() {
        val root = directory.resolve("sessions")
        val child = FakeProcess(true)
        var clock = 0L
        MasterDnsDesktopAdapter(
            executable = prepareExecutable(),
            privateWorkRoot = root,
            readinessHost = "a".repeat(256),
            processLauncher = { _, _, _, _ -> child },
            engineLog = { _, _, _ -> },
            nanoTime = { clock },
            waitForStartup = { clock = Long.MAX_VALUE },
        ).use { adapter ->
            val failure = adapter.start(config()) as MasterDnsDesktopState.Failed
            assertEquals("MasterDNS SOCKS readiness timed out", failure.reason)
        }
        assertFalse(child.isAlive)
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `persistent bind conflicts stop at three launches without leaking any temporary files`() {
        val root = directory.resolve("sessions")
        val ports = ArrayDeque(listOf(18_001, 18_002))
        var launches = 0
        val adapter = createAdapter(
            root,
            processLauncher = { _, configFile, _, _ ->
                val port = 18_000 + launches++
                assertTrue(Files.readString(configFile).contains("LISTEN_PORT = $port\n"))
                FakeProcess(true, "listen tcp 127.0.0.1:$port: bind: address already in use\n")
                    .apply { exitUnexpectedly() }
            },
            allocateRetryPort = { ports.removeFirst() },
        )
        val failure = adapter.start(config()) as MasterDnsDesktopState.Failed
        assertEquals("MasterDNS SOCKS port is already in use", failure.reason)
        assertEquals(3, launches)
        assertTrue(ports.isEmpty())
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `missing executable rejects startup without creating a workspace`() {
        val root = directory.resolve("sessions")
        val adapter = MasterDnsDesktopAdapter(
            executable = adapterExecutable(),
            privateWorkRoot = root,
            processLauncher = { _, _, _, _ -> error("Unexpected launch") },
        )
        val failure = adapter.start(config()) as MasterDnsDesktopState.Failed
        assertEquals("MasterDNS executable not found: ${adapterExecutable()}", failure.reason)
        assertFalse(Files.exists(root))
    }

    @Test
    fun `malformed success replies cannot mark the proxy ready`() {
        val replies = listOf(
            byteArrayOf(5, 0, 1, 1, 127, 0, 0, 1, 0, 80),
            byteArrayOf(5, 0, 0, 3, 0, 0, 80),
            byteArrayOf(4, 0, 0, 1, 127, 0, 0, 1, 0, 80),
        )
        val target = "a".repeat(255)
        val root = directory.resolve("sessions")
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        replies.forEach { reply ->
            java.net.ServerSocket(0, 1, loopback).use { server ->
                server.soTimeout = 5_000
                val child = FakeProcess(true)
                val responder = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        val output = socket.getOutputStream()
                        assertTrue(input.readNBytes(3).contentEquals(byteArrayOf(5, 1, 0)))
                        output.write(byteArrayOf(5, 0))
                        val request = byteArrayOf(5, 1, 0, 3, -1) + target.toByteArray() + byteArrayOf(-1, -1)
                        assertTrue(input.readNBytes(request.size).contentEquals(request))
                        output.write(reply)
                    }
                }
                var clock = 0L
                val state = MasterDnsDesktopAdapter(
                    executable = prepareExecutable(),
                    privateWorkRoot = root,
                    readinessHost = target,
                    readinessPort = 65535,
                    processLauncher = { _, _, _, _ -> child },
                    engineLog = { _, _, _ -> },
                    nanoTime = { clock },
                    waitForStartup = { clock = Long.MAX_VALUE },
                ).use { it.start(config().copy(socksPort = server.localPort)) }
                responder.get(5, TimeUnit.SECONDS)
                assertFalse(child.isAlive)
                assertTrue(
                    state is MasterDnsDesktopState.Failed,
                    "Unexpected readiness for ${reply.contentToString()}",
                )
            }
        }
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `strict payload escapes are decoded before writing configuration and validating resolvers`() {
        val workRoot = directory.resolve("work")
        val child = FakeProcess(cooperativeStop = true)
        val adapter = createAdapter(
            workRoot,
            processLauncher = { _, configFile, resolverFile, _ ->
                assertTrue(Files.readString(configFile).startsWith("# a/b\b\u000C\tΩ\nx = 1\n"))
                assertEquals("", Files.readString(resolverFile))
                child
            },
            readinessProbe = { _, _, _, _, _ -> true },
        )
        val payload = """
            {
                "configToml":"# a\/b\b\f\t\u03A9\r\nx = 1",
                "resolvers":[],
                "socksPort":65535,
                "executable":"${jsonEscaped(adapterExecutable().toString())}"
            }
        """.trimIndent()
        val invalid = payload.replace("[]", """["dns\u007f.example"]""")
        val denial = assertThrows(IllegalStateException::class.java) { adapter.start(invalid) }
        assertEquals("Resolver entries must be non-empty single-line values", denial.message)
        assertFalse(Files.exists(workRoot))

        adapter.start(payload).use { session ->
            assertEquals(65535, session.port)
            assertTrue(session.isAlive())
        }
        assertEquals(1, child.destroyCalls)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }
}

internal class MasterDnsDesktopAdapterRecoveryTest : MasterDnsReadinessContract() {
    @Test
    fun `incomplete JSON values and invalid integer forms cannot create a process`() {
        val root = directory.resolve("work")
        val adapter = createAdapter(root, processLauncher = { _, _, _, _ -> error("Unexpected launch") })
        val invalid = listOf(
            "{}",
            "{\"configToml\":\"unterminated",
            "{\"configToml\":\"incomplete\\",
            "{\"configToml\":\"bad\\z\"}",
            "{\"configToml\":\"bad\u0001\"}",
            "{\"socksPort\":-}",
            "{\"socksPort\":-01}",
            "{\"socksPort\":1",
            "{\"socksPort\":1.0}",
            "{\"resolvers\":[\"one\" \"two\"]}",
        )
        invalid.forEach { payload ->
            assertThrows(IllegalArgumentException::class.java) { adapter.start(payload) }
        }
        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        listOf(-1, 0, 65536).forEach { port ->
            val payload = org.json.JSONObject(configJson()).put("socksPort", port).toString()
            val failure = assertThrows(IllegalStateException::class.java) { adapter.start(payload) }
            assertEquals("SOCKS port out of range", failure.message)
        }
        assertFalse(Files.exists(root))
    }

    @Test
    fun `stopping while retry allocation fails takes precedence over the stale bind error`() {
        val root = directory.resolve("work")
        for (failure in listOf(java.io.IOException(), SecurityException())) {
            val child = FakeProcess(true, "listen tcp 127.0.0.1:18000: bind: address already in use\n")
            child.exitUnexpectedly()
            lateinit var adapter: MasterDnsDesktopAdapter
            adapter = createAdapter(
                root,
                processLauncher = { _, _, _, _ -> child },
                allocateRetryPort = {
                    adapter.stop()
                    throw failure
                },
            )
            assertEquals(MasterDnsDesktopState.Idle, adapter.start(config()))
            assertEquals(MasterDnsDesktopState.Idle, adapter.state())
            assertEquals(0L, Files.list(root).use { it.count() })
        }
    }

    @Test
    fun `readiness timeout after stop cannot fail the replacement process`() {
        val root = directory.resolve("work")
        var now = 0L
        val first = FakeProcess(true)
        val second = FakeProcess(true)
        val children = ArrayDeque(listOf(first, second))
        lateinit var adapter: MasterDnsDesktopAdapter
        adapter = createAdapter(
            root,
            startupTimeoutMillis = 100,
            processLauncher = { _, _, _, _ -> children.removeFirst() },
            nanoTime = { now },
            readinessProbe = { _, port, _, _, _ -> port == 18001 },
            waitForStartup = {
                now = TimeUnit.SECONDS.toNanos(1)
                adapter.start(config().copy(socksPort = 18001))
            },
        )

        adapter.use {
            assertEquals(MasterDnsDesktopState.Idle, adapter.start(config()))
            assertEquals(18001, (adapter.state() as MasterDnsDesktopState.Running).socksPort)
            assertFalse(first.isAlive)
            assertTrue(second.isAlive)
        }
        assertFalse(second.isAlive)
        assertEquals(0L, Files.list(root).use { it.count() })
    }

    @Test
    fun `launcher failure removes private startup files`() {
        val workRoot = directory.resolve("masterdns-work")
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> throw IllegalStateException("startup rejected") },
        )

        val state = adapter.start(config())

        assertTrue(state is MasterDnsDesktopState.Failed)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `adapter rejects invalid readiness settings at construction`() {
        val workRoot = directory.resolve("masterdns-work")
        val launcher: (Path, Path, Path, Path) -> Process = { _, _, _, _ -> FakeProcess(true) }

        listOf<() -> MasterDnsDesktopAdapter>(
            { createAdapter(workRoot, startupTimeoutMillis = 0, processLauncher = launcher) },
            { createAdapter(workRoot, readinessHost = " ", processLauncher = launcher) },
            { createAdapter(workRoot, readinessPort = 0, processLauncher = launcher) },
            { createAdapter(workRoot, readinessPort = 65_536, processLauncher = launcher) },
            { createAdapter(workRoot, connectTimeoutMillis = 0, processLauncher = launcher) },
        ).forEach { construct ->
            assertThrows(IllegalArgumentException::class.java) { construct() }
        }
    }

    @Test
    fun `readiness timeout forcibly stops child and removes private files`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = false)
        var currentTime = 0L
        val adapter = createAdapter(
            workRoot = workRoot,
            startupTimeoutMillis = 500,
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> false },
            nanoTime = { currentTime },
            waitForStartup = { milliseconds -> currentTime += TimeUnit.MILLISECONDS.toNanos(milliseconds) },
        )

        val state = adapter.start(config())

        assertTrue(state is MasterDnsDesktopState.Failed)
        assertEquals(1, child.destroyCalls)
        assertEquals(1, child.destroyForciblyCalls)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `startup failure records MasterDNS output before deleting its private log`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = true).also { it.exitUnexpectedly() }
        val captured = mutableListOf<String>()
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, directory ->
                Files.writeString(directory.resolve("masterdns.log"), "startup error: resolver refused connection\n")
                child
            },
            readinessProbe = { _, _, _, _, _ -> false },
            engineLog = { _, component, message -> captured += "$component $message" },
        )

        val state = adapter.start(config())

        assertTrue(state is MasterDnsDesktopState.Failed)
        assertFalse(Files.exists(workRoot) && Files.list(workRoot).use { it.findAny().isPresent })
        assertTrue(captured.any { it.contains("masterdns") && it.contains("resolver refused connection") })
    }

    @Test
    fun `startup retries a confirmed address conflict with a new SOCKS port`() {
        val workRoot = directory.resolve("masterdns-work")
        val conflictedChild = FakeProcess(
            cooperativeStop = true,
            output = "listen tcp 127.0.0.1:18000: bind: address already in use\n",
        ).also { it.exitUnexpectedly() }
        val readyChild = FakeProcess(cooperativeStop = true)
        val launchedPorts = mutableListOf<Int>()
        val allocatedPorts = ArrayDeque(listOf(18_001))
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, configFile, _, _ ->
                val port = Regex("LISTEN_PORT = (\\d+)").find(Files.readString(configFile))!!.groupValues[1].toInt()
                launchedPorts += port
                if (launchedPorts.size == 1) conflictedChild else readyChild
            },
            readinessProbe = { _, port, _, _, _ -> port == 18_001 },
            allocateRetryPort = { allocatedPorts.removeFirst() },
        )

        val state = adapter.start(config())

        assertEquals(listOf(18_000, 18_001), launchedPorts)
        assertEquals(MasterDnsDesktopState.Running(18_001, (state as MasterDnsDesktopState.Running).logFile), state)
        adapter.stop()
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `startup does not retry failures without an address conflict marker`() {
        val workRoot = directory.resolve("masterdns-work")
        val failedChild = FakeProcess(cooperativeStop = true, output = "resolver initialization failed\n")
            .also { it.exitUnexpectedly() }
        var launches = 0
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ ->
                launches++
                failedChild
            },
            allocateRetryPort = { error("A non-port failure must not allocate a retry port") },
        )

        val state = adapter.start(config())

        assertEquals(1, launches)
        assertEquals("MasterDNS exited during startup (exit=0)", (state as MasterDnsDesktopState.Failed).reason)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `startup does not retry a conflict for a different listener port`() {
        val workRoot = directory.resolve("masterdns-work")
        val failedChild = FakeProcess(
            cooperativeStop = true,
            output = "listen tcp 127.0.0.1:18001: bind: address already in use\n",
        ).also { it.exitUnexpectedly() }
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> failedChild },
            allocateRetryPort = { error("A conflict on another port must not trigger a retry") },
        )

        val state = adapter.start(config())

        assertEquals("MasterDNS exited during startup (exit=0)", (state as MasterDnsDesktopState.Failed).reason)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `stop during retry port allocation prevents startup from being resurrected`() {
        val workRoot = directory.resolve("masterdns-work")
        val conflictedChild = FakeProcess(
            cooperativeStop = true,
            output = "listen tcp 127.0.0.1:18000: bind: address already in use\n",
        ).also { it.exitUnexpectedly() }
        var launches = 0
        lateinit var adapter: MasterDnsDesktopAdapter
        adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ ->
                launches++
                conflictedChild
            },
            allocateRetryPort = {
                adapter.stop()
                18_001
            },
        )

        val state = adapter.start(config())

        assertEquals(MasterDnsDesktopState.Idle, state)
        assertEquals(1, launches)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `superseded retry does not publish a newer start as its session`() {
        val workRoot = directory.resolve("masterdns-work")
        val enteredPortAllocation = CountDownLatch(1)
        val releasePortAllocation = CountDownLatch(1)
        val conflictedChild = FakeProcess(
            cooperativeStop = true,
            output = "listen tcp 127.0.0.1:18000: bind: address already in use\n",
        ).also { it.exitUnexpectedly() }
        val replacementChild = FakeProcess(cooperativeStop = true)
        val launches = AtomicReference(0)
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ ->
                if (launches.getAndSet(1) == 0) conflictedChild else replacementChild
            },
            readinessProbe = { _, port, _, _, _ -> port == 18_000 },
            allocateRetryPort = {
                enteredPortAllocation.countDown()
                releasePortAllocation.await()
                18_001
            },
        )
        val staleSession = AtomicReference<ru.ozero.desktop.vpn.core.ProxyEngineSession?>()
        val staleFailure = AtomicReference<Throwable?>()
        val staleStart = Thread {
            try {
                staleSession.set(adapter.start(configJson()))
            } catch (failure: Throwable) {
                staleFailure.set(failure)
            }
        }
        staleStart.start()

        assertTrue(enteredPortAllocation.await(2, TimeUnit.SECONDS))
        val currentSession = adapter.start(configJson())
        try {
            releasePortAllocation.countDown()
            staleStart.join(2_000)

            assertFalse(staleStart.isAlive)
            assertNull(staleSession.get())
            assertTrue(staleFailure.get() is IllegalStateException)
            assertTrue(replacementChild.isAlive)
            assertTrue(adapter.state() is MasterDnsDesktopState.Running)
        } finally {
            releasePortAllocation.countDown()
            currentSession.close()
        }
        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `closing an old session does not stop a newer child`() {
        val workRoot = directory.resolve("masterdns-work")
        val children = mutableListOf<FakeProcess>()
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> FakeProcess(cooperativeStop = true).also(children::add) },
            readinessProbe = { _, _, _, _, _ -> true },
        )

        val oldSession = adapter.start(configJson())
        val currentSession = adapter.start(configJson())
        try {
            oldSession.close()

            assertEquals(2, children.size)
            assertTrue(children[1].isAlive)
            assertTrue(adapter.state() is MasterDnsDesktopState.Running)
        } finally {
            currentSession.close()
        }
        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `retry port allocation failure preserves the port conflict result`() {
        val workRoot = directory.resolve("masterdns-work")
        val conflictedChild = FakeProcess(
            cooperativeStop = true,
            output = "listen tcp 127.0.0.1:18000: bind: address already in use\n",
        ).also { it.exitUnexpectedly() }
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> conflictedChild },
            allocateRetryPort = { throw java.net.BindException("Address unavailable") },
        )

        val state = adapter.start(config())

        assertEquals("MasterDNS SOCKS port is already in use", (state as MasterDnsDesktopState.Failed).reason)
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `retry port allocation cancellation propagates`() {
        val workRoot = directory.resolve("masterdns-work")
        val conflictedChild = FakeProcess(
            cooperativeStop = true,
            output = "listen tcp 127.0.0.1:18000: bind: address already in use\n",
        ).also { it.exitUnexpectedly() }
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> conflictedChild },
            allocateRetryPort = { throw CancellationException("retry canceled") },
        )

        assertThrows(CancellationException::class.java) { adapter.start(config()) }
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `invalid endpoint and resolver inputs fail before creating a session directory`() {
        val workRoot = directory.resolve("masterdns-work")
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> error("Invalid settings must not launch the client") },
        )

        val invalidResults = listOf(
            adapter.start(config().copy(socksPort = 0)) to "SOCKS port out of range",
            adapter.start(config().copy(resolvers = listOf(""))) to
                "Resolver entries must be non-empty single-line values",
            adapter.start(config().copy(resolvers = listOf("resolver\nextra"))) to
                "Resolver entries must be non-empty single-line values",
            adapter.start(config().copy(configToml = "\"SOCKS5_AUTH\" = true # enabled")) to
                "Authenticated MasterDNS SOCKS is not supported by the Desktop bridge",
        )

        invalidResults.forEach { (state, reason) ->
            assertEquals(MasterDnsDesktopState.Failed(reason), state)
        }
        assertFalse(Files.exists(workRoot))
    }

    @Test
    fun `stop terminates ready child and removes its private session directory`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = false)
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> true },
        )

        val state = adapter.start(config()) as MasterDnsDesktopState.Running
        val runDirectory = state.logFile.parent
        assertTrue(Files.isDirectory(runDirectory))

        adapter.stop()

        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        assertEquals(1, child.destroyCalls)
        assertEquals(1, child.destroyForciblyCalls)
        assertFalse(Files.exists(runDirectory))
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `stop can cancel startup while readiness wait is in progress`() {
        val enteredReadinessWait = CountDownLatch(1)
        val releaseReadinessWait = CountDownLatch(1)
        val stopReturned = CountDownLatch(1)
        val result = AtomicReference<MasterDnsDesktopState?>()
        val child = FakeProcess(cooperativeStop = true)
        val adapter = createAdapter(
            workRoot = directory.resolve("masterdns-work"),
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> false },
            waitForStartup = {
                enteredReadinessWait.countDown()
                releaseReadinessWait.await()
            },
        )
        val startup = Thread { result.set(adapter.start(config())) }
        startup.start()

        assertTrue(enteredReadinessWait.await(2, TimeUnit.SECONDS))
        val stopper = Thread {
            adapter.stop()
            stopReturned.countDown()
        }
        stopper.start()
        val stoppedWhileWaiting = try {
            stopReturned.await(2, TimeUnit.SECONDS)
        } finally {
            releaseReadinessWait.countDown()
        }
        startup.join(2_000)
        stopper.join(2_000)

        assertTrue(stoppedWhileWaiting)
        assertFalse(startup.isAlive)
        assertFalse(stopper.isAlive)
        assertEquals(MasterDnsDesktopState.Idle, result.get())
        assertEquals(0L, Files.list(directory.resolve("masterdns-work")).use { it.count() })
    }

    @Test
    fun `state reports and cleans a child that exits after readiness`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = true)
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> true },
        )

        val running = adapter.start(config()) as MasterDnsDesktopState.Running
        assertTrue(Files.exists(running.logFile))
        child.exitUnexpectedly()

        val failed = adapter.state() as MasterDnsDesktopState.Failed

        assertEquals("MasterDNS exited after readiness (exit=0)", failed.reason)
        assertFalse(Files.exists(running.logFile.parent))
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }
}

internal class MasterDnsDesktopAdapterContractTest : MasterDnsReadinessContract() {
    @Test
    fun `non ASCII integers and signed unicode escapes fail before launch`() {
        val root = directory.resolve("sessions")
        val adapter = createAdapter(root, processLauncher = { _, _, _, _ -> error("Unexpected launch") })
        val input = configJson()
        for (invalid in listOf(
            input.replace("18000", "１８０００"),
            input.replace("placeholder", "\\u+041"),
            input.replace("placeholder", "\\u-041"),
            input.replace("placeholder", "\\u００４１"),
        )) {
            assertThrows(IllegalArgumentException::class.java) { adapter.start(invalid) }
        }
        assertFalse(Files.exists(root))
    }

    @Test
    fun `output stream setup failure stops the launched process before removing private files`() {
        val root = directory.resolve("sessions")
        val child = object : FakeProcess(true) {
            override fun getInputStream(): InputStream = throw java.io.IOException("no output pipe")
        }
        createAdapter(root, processLauncher = { _, _, _, _ -> child }).use { adapter ->
            val failure = adapter.start(config()) as MasterDnsDesktopState.Failed
            assertTrue(failure.reason.contains("no output pipe"))
            assertFalse(child.isAlive)
            assertTrue(Files.list(root).use { it.findAny().isEmpty })
        }
        assertEquals(1, child.destroyCalls)
    }

    @Test
    fun `failed wait after normal exit does not force termination of a dead child`() {
        val root = directory.resolve("sessions")
        val child = object : FakeProcess(true) {
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = error("wait unavailable")
        }
        val adapter = createAdapter(
            root,
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ -> true },
        )
        adapter.use { assertTrue(it.start(config()) is MasterDnsDesktopState.Running) }
        assertFalse(child.isAlive)
        assertEquals(1, child.destroyCalls)
        assertEquals(0, child.destroyForciblyCalls)
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `unreadable exit status and missing log still allow cleanup before and after readiness`() {
        val root = directory.resolve("sessions")
        for (ready in listOf(false, true)) {
            val child = object : FakeProcess(true) {
                override fun exitValue(): Int = throw IllegalThreadStateException("unknown exit status")
            }
            val adapter = createAdapter(
                root,
                processLauncher = { _, _, _, dir ->
                    Files.delete(dir.resolve("masterdns.log"))
                    if (!ready) child.exitUnexpectedly()
                    child
                },
                readinessProbe = { _, _, _, _, _ -> true },
            )
            adapter.use {
                val result = it.start(config())
                if (ready) {
                    assertTrue(result is MasterDnsDesktopState.Running)
                    child.exitUnexpectedly()
                }
                val failure = it.state() as MasterDnsDesktopState.Failed
                assertTrue(failure.reason.contains(if (ready) "after readiness" else "during startup"))
                assertTrue(Files.list(root).use { paths -> paths.findAny().isEmpty })
            }
        }
    }

    @Test
    fun `exit reported just after stop cannot replace idle state with stale failure`() {
        val root = directory.resolve("sessions")
        lateinit var adapter: MasterDnsDesktopAdapter
        val child = object : FakeProcess(true) {
            override fun isAlive(): Boolean {
                if (super.isAlive()) {
                    exitUnexpectedly()
                    adapter.stop()
                }
                return false
            }
        }
        adapter = createAdapter(root, processLauncher = { _, _, _, _ -> child })
        assertEquals(MasterDnsDesktopState.Idle, adapter.start(config()))
        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        assertTrue(Files.list(root).use { it.findAny().isEmpty })
    }

    @Test
    fun `desktop config json rejects malformed and unsupported fields before launching`() {
        val workRoot = directory.resolve("masterdns-work")
        var launcherCalls = 0
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, _, _, _ ->
                launcherCalls++
                error("Invalid JSON must not launch the client")
            },
        )
        val executableField = "\"executable\":\"${jsonEscaped(adapterExecutable().toString())}\""
        val wrongExecutableField = "\"executable\":\"${directory.resolve("other-client")}\""
        val controlPayload = "x\u0001"
        val invalidPayloads = listOf(
            """{"configToml":"x","resolvers":[],"socksPort":18000,$executableField,"extra":true}""",
            """{"configToml":"x","configToml":"y","resolvers":[],"socksPort":18000,$executableField}""",
            """{"configToml":"x","resolvers":[],"socksPort":018000,$executableField}""",
            """{"configToml":"x","resolvers":[],"socksPort":2147483648,$executableField}""",
            """{"configToml":"x","resolvers":[],"socksPort":18000,$executableField} trailing""",
            """{"resolvers":[],"socksPort":18000,$executableField}""",
            """{"configToml":"x","socksPort":18000,$executableField}""",
            """{"configToml":"x","resolvers":[],$executableField}""",
            """{"configToml":"x","resolvers":[],"socksPort":18000}""",
            """{"configToml":"x","resolvers":[1],"socksPort":18000,$executableField}""",
            """{"configToml":"x\q","resolvers":[],"socksPort":18000,$executableField}""",
            """{"configToml":"$controlPayload","resolvers":[],"socksPort":18000,$executableField}""",
            """{"configToml":"x\u12ZZ","resolvers":[],"socksPort":18000,$executableField}""",
            """{"configToml":"x\u12""",
            """{"configToml":"x\""",
            "not a JSON object",
            """{"configToml":"x","resolvers":[],"socksPort":18000,$wrongExecutableField}""",
        )

        invalidPayloads.forEach { payload ->
            org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException::class.java) {
                adapter.start(payload)
            }
        }

        assertEquals(0, launcherCalls)
        assertFalse(Files.exists(workRoot))
    }

    @Test
    fun `desktop config json starts with preserved settings and authoritative local endpoint`() {
        val workRoot = directory.resolve("masterdns-work")
        val child = FakeProcess(cooperativeStop = true)
        var writtenToml: String? = null
        var writtenResolvers: String? = null
        val adapter = createAdapter(
            workRoot = workRoot,
            processLauncher = { _, configFile, resolversFile, _ ->
                writtenToml = Files.readString(configFile)
                writtenResolvers = Files.readString(resolversFile)
                child
            },
            readinessProbe = { host, port, target, targetPort, timeout ->
                assertEquals("127.0.0.1", host)
                assertEquals(18_000, port)
                assertEquals("1.1.1.1", target)
                assertEquals(443, targetPort)
                assertEquals(3_000, timeout)
                true
            },
        )
        val configToml = """
            ENCRYPTION_KEY = "safe"
            EXTRA = "a/b\c!"
            listen_ip = "0.0.0.0"
            LISTEN_PORT = 9
            PROTOCOL_TYPE = "TCP"
            "SOCKS5_AUTH" = false
            LOCAL_DNS_ENABLED = true
            OZERO_READINESS_HOST = "invalid"
        """.trimIndent()
        val payload = """
            {
              "configToml":"${jsonEscaped(configToml)}",
              "resolvers":["1.1.1.1","2001:4860:4860::8888"],
              "socksPort":18000,
              "executable":"${jsonEscaped(adapterExecutable().toString())}"
            }
        """.trimIndent()

        val session = adapter.start(payload)

        assertEquals("127.0.0.1", session.host)
        assertEquals(18_000, session.port)
        assertTrue(session.isAlive())
        val toml = requireNotNull(writtenToml)
        assertTrue(toml.contains("ENCRYPTION_KEY = \"safe\""))
        assertTrue(toml.contains("EXTRA = \"a/b\\c!\""))
        assertFalse(toml.contains("0.0.0.0"))
        assertFalse(toml.contains("LISTEN_PORT = 9"))
        assertFalse(toml.contains("PROTOCOL_TYPE = \"TCP\""))
        assertFalse(toml.contains("\"SOCKS5_AUTH\" = false"))
        assertFalse(toml.contains("LOCAL_DNS_ENABLED = true"))
        assertFalse(toml.contains("OZERO_READINESS_HOST"))
        assertTrue(toml.contains("LISTEN_IP = \"127.0.0.1\""))
        assertTrue(toml.contains("LISTEN_PORT = 18000"))
        assertTrue(toml.contains("PROTOCOL_TYPE = \"SOCKS5\""))
        assertTrue(toml.contains("SOCKS5_AUTH = false"))
        assertTrue(toml.contains("LOCAL_DNS_ENABLED = false"))
        assertEquals("1.1.1.1\n2001:4860:4860::8888\n", writtenResolvers)

        session.close()

        assertEquals(MasterDnsDesktopState.Idle, adapter.state())
        assertEquals(0L, Files.list(workRoot).use { it.count() })
    }

    @Test
    fun `real readiness probe retries rejected and incomplete replies and accepts each SOCKS address family`() {
        val root = directory.resolve("sessions")
        val loopback = java.net.InetAddress.getByName("127.0.0.1")
        val target = "probe.example".toByteArray()
        val request = byteArrayOf(5, 1, 0, 3, target.size.toByte()) + target + byteArrayOf(1, -69)
        for (address in listOf(
            byteArrayOf(1, 127, 0, 0, 1),
            byteArrayOf(3, 3, 97, 98, 99),
            byteArrayOf(4) + ByteArray(16),
        )) {
            java.net.ServerSocket(0, 8, loopback).use { server ->
                server.soTimeout = 3_000
                val child = FakeProcess(true)
                prepareExecutable()
                val replies = listOf(
                    byteArrayOf(5, 2, 0, 1),
                    byteArrayOf(5, 0, 0, 7),
                    byteArrayOf(5, 0, 0, 3),
                    byteArrayOf(5, 0, 0, 1, 127),
                    byteArrayOf(5, 0, 0) + address + byteArrayOf(0, 80),
                )
                val responder = CompletableFuture.runAsync {
                    server.accept().use { socket ->
                        socket.soTimeout = 3_000
                        assertTrue(socket.getInputStream().readNBytes(3).contentEquals(byteArrayOf(5, 1, 0)))
                        socket.getOutputStream().write(byteArrayOf(4, 0))
                    }
                    server.accept().use { socket ->
                        socket.soTimeout = 3_000
                        assertTrue(socket.getInputStream().readNBytes(3).contentEquals(byteArrayOf(5, 1, 0)))
                        socket.getOutputStream().write(byteArrayOf(5, -1))
                    }
                    replies.forEach { reply ->
                        server.accept().use { socket ->
                            socket.soTimeout = 3_000
                            val input = socket.getInputStream()
                            assertTrue(input.readNBytes(3).contentEquals(byteArrayOf(5, 1, 0)))
                            socket.getOutputStream().write(byteArrayOf(5, 0))
                            assertTrue(input.readNBytes(request.size).contentEquals(request))
                            socket.getOutputStream().write(reply)
                        }
                    }
                }
                var waits = 0
                MasterDnsDesktopAdapter(
                    executable = adapterExecutable(),
                    privateWorkRoot = root,
                    readinessHost = "probe.example",
                    processLauncher = { _, _, _, _ -> child },
                    engineLog = { _, _, _ -> },
                    waitForStartup = { check(++waits <= replies.size + 1) },
                ).use { adapter ->
                    val result = adapter.start(config().copy(socksPort = server.localPort))
                    responder.get(5, TimeUnit.SECONDS)
                    assertTrue(result is MasterDnsDesktopState.Running)
                    assertEquals(replies.size + 1, waits)
                }
                assertFalse(child.isAlive)
                assertEquals(0L, Files.list(root).use { it.count() })
            }
        }
    }

    @Test
    fun `interruption stops the child and respects a concurrent stop`() {
        for (superseded in listOf(false, true)) {
            verifyInterruptedStartup(superseded)
        }
    }

    private fun verifyInterruptedStartup(superseded: Boolean) {
        val root = directory.resolve("sessions")
        val child = FakeProcess(false)
        lateinit var adapter: MasterDnsDesktopAdapter
        adapter = createAdapter(
            root,
            processLauncher = { _, _, _, _ -> child },
            waitForStartup = {
                if (superseded) adapter.stop()
                throw InterruptedException()
            },
        )
        adapter.use {
            val state = try {
                adapter.start(config())
            } finally {
                val interrupted = Thread.interrupted()
                if (superseded) assertTrue(interrupted)
            }
            if (superseded) {
                assertEquals(MasterDnsDesktopState.Idle, state)
            } else {
                assertEquals(MasterDnsDesktopState.Failed("Interrupted waiting for MasterDNS readiness"), state)
            }
            assertEquals(1, child.destroyForciblyCalls)
            assertEquals(0L, Files.list(root).use { it.count() })
        }
    }

    @Test
    fun `successful probe after cancellation does not resurrect the stopped process`() {
        val child = FakeProcess(true)
        lateinit var adapter: MasterDnsDesktopAdapter
        adapter = createAdapter(
            directory.resolve("sessions"),
            processLauncher = { _, _, _, _ -> child },
            readinessProbe = { _, _, _, _, _ ->
                adapter.stop()
                true
            },
        )
        adapter.use {
            assertEquals(MasterDnsDesktopState.Idle, it.start(config()))
            assertEquals(MasterDnsDesktopState.Idle, it.state())
            assertFalse(child.isAlive)
        }
    }

    @Test
    fun `invalid private work root fails before launching and recovers after repair`() {
        val root = Files.createFile(directory.resolve("sessions"))
        val child = FakeProcess(true)
        var launches = 0
        createAdapter(
            root,
            processLauncher = { _, _, _, _ ->
                launches++
                child
            },
            readinessProbe = { _, _, _, _, _ -> true },
        ).use {
            val result = it.start(config()) as MasterDnsDesktopState.Failed
            assertTrue(result.reason.startsWith("Cannot create private MasterDNS work directory"))
            assertEquals(0, launches)
            Files.delete(root)
            assertTrue(it.start(config()) is MasterDnsDesktopState.Running)
            assertEquals(1, launches)
        }
        assertFalse(child.isAlive)
    }

    @Test
    fun `retry allocation denial or unusable port preserves bind failure without another launch`() {
        val root = directory.resolve("sessions")
        val allocators = listOf<() -> Int>({ throw SecurityException() }, { 0 }, { 65_536 }, { 18_000 })
        for (allocate in allocators) {
            var launches = 0
            createAdapter(
                root,
                processLauncher = { _, _, _, _ ->
                    launches++
                    FakeProcess(true, "listen tcp 127.0.0.1:18000: bind: address already in use")
                        .also { it.exitUnexpectedly() }
                },
                allocateRetryPort = allocate,
            ).use {
                val state = it.start(config()) as MasterDnsDesktopState.Failed
                assertEquals("MasterDNS SOCKS port is already in use", state.reason)
                assertEquals(1, launches)
                assertEquals(0L, Files.list(root).use { paths -> paths.count() })
            }
        }
    }
}

internal abstract class MasterDnsReadinessContract {
    @TempDir
    lateinit var directory: Path

    protected fun createAdapter(
        workRoot: Path,
        startupTimeoutMillis: Long = 1_000,
        readinessHost: String = "1.1.1.1",
        readinessPort: Int = 443,
        connectTimeoutMillis: Int = 3_000,
        processLauncher: (Path, Path, Path, Path) -> Process,
        readinessProbe: (String, Int, String, Int, Int) -> Boolean = { _, _, _, _, _ -> false },
        nanoTime: () -> Long = System::nanoTime,
        waitForStartup: (Long) -> Unit = {},
        engineLog: (ru.ozero.desktop.settings.DesktopLogStore.Level, String, String) -> Unit = { _, _, _ -> },
        allocateRetryPort: () -> Int = { 18_001 },
    ): MasterDnsDesktopAdapter {
        val executable = prepareExecutable()
        return MasterDnsDesktopAdapter(
            executable = executable,
            privateWorkRoot = workRoot,
            startupTimeoutMillis = startupTimeoutMillis,
            readinessHost = readinessHost,
            readinessPort = readinessPort,
            connectTimeoutMillis = connectTimeoutMillis,
            processLauncher = processLauncher,
            readinessProbe = readinessProbe,
            nanoTime = nanoTime,
            waitForStartup = waitForStartup,
            engineLog = engineLog,
            allocateRetryPort = allocateRetryPort,
        )
    }

    protected fun prepareExecutable(): Path {
        val executable = directory.resolve("masterdnsvpn-client")
        Files.write(executable, byteArrayOf())
        if ("posix" in executable.fileSystem.supportedFileAttributeViews()) {
            Files.setPosixFilePermissions(
                executable,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        } else {
            executable.toFile().setExecutable(true)
        }
        return executable
    }

    protected fun config() = MasterDnsDesktopConfig(
        configToml = "ENCRYPTION_KEY = \"placeholder\"",
        resolvers = listOf("1.1.1.1"),
        socksPort = 18_000,
    )

    protected fun configJson(): String = org.json.JSONObject()
        .put("configToml", config().configToml)
        .put("resolvers", org.json.JSONArray(config().resolvers))
        .put("socksPort", config().socksPort)
        .put("executable", adapterExecutable().toAbsolutePath().toString())
        .toString()

    protected fun jsonEscaped(value: String): String = buildString(value.length) {
        value.forEach { character ->
            when (character) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (character.code < 0x20) {
                    append("\\u%04x".format(character.code))
                } else {
                    append(character)
                }
            }
        }
    }

    protected fun adapterExecutable(): Path = directory.resolve("masterdnsvpn-client")

    protected open class FakeProcess(
        private val cooperativeStop: Boolean,
        private val output: String = "",
    ) : Process() {
        private var alive = true
        private val exitFuture = CompletableFuture<Process>()
        var destroyCalls = 0
            private set
        var destroyForciblyCalls = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(output.toByteArray())

        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())

        override fun waitFor(): Int {
            if (alive) throw IllegalThreadStateException("Process is still running")
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive

        override fun onExit(): CompletableFuture<Process> = exitFuture

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("Process is still running")
            return 0
        }

        override fun destroy() {
            destroyCalls++
            if (cooperativeStop) exitUnexpectedly()
        }

        override fun destroyForcibly(): Process {
            destroyForciblyCalls++
            exitUnexpectedly()
            return this
        }

        fun exitUnexpectedly() {
            alive = false
            exitFuture.complete(this)
        }

        override fun isAlive(): Boolean = alive
    }
}
