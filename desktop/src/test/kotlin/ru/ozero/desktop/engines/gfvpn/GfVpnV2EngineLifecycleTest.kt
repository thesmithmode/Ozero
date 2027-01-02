package ru.ozero.desktop.engines.gfvpn

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.UncheckedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** Process lifecycle of gfVPN v2 with real child processes (scripts and, when staged, real Xray). */
class GfVpnV2EngineLifecycleTest {
    @TempDir
    lateinit var tempDir: Path

    private val uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
    private val vless = "vless://$uuid@127.0.0.1:9?type=tcp&security=none#DE one"
    private val hy2 = "hy2://pw@127.0.0.1:9#NL hy"

    @BeforeEach
    fun linuxOnly() {
        assumeTrue(System.getProperty("os.name").startsWith("Linux", ignoreCase = true), "POSIX scripts need Linux")
    }

    private fun script(name: String, body: String): Path {
        val file = tempDir.resolve(name)
        Files.writeString(file, "#!/bin/sh\n$body\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
        return file
    }

    private fun engine(
        binaries: (GfVpnRuntimeKind) -> Path?,
        probe: GfVpnLatencyProbe = GfVpnLatencyProbe { 1L },
        startupTimeoutMs: Long = 3_000,
        shutdownTimeoutMs: Long = 500,
        maxAttempts: Int = GfVpnV2Engine.DEFAULT_MAX_ATTEMPTS,
    ) = GfVpnV2Engine(
        binaries, tempDir.resolve("work"), probe, startupTimeoutMs, shutdownTimeoutMs, maxAttempts,
        trafficProbe = { _, _ -> true },
    )

    @Test
    fun interruptedProcessCreationCleansFilesWithoutRetrying() {
        val binary = script("runtime", "exit 0")
        var launches = 0
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            processStarter = {
                launches++
                throw InterruptedException("interrupted before launch")
            },
        )
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                engine.start(GfVpnV2Engine.configJson(listOf(vless, hy2)))
            }
            assertTrue(failure.message.orEmpty().contains("прерван"))
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1, launches)
            assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isEmpty })
        } finally {
            Thread.interrupted()
            engine.closeOwnedProcess()
        }
    }

    @Test
    fun interruptionWhileStagingRuntimePreventsProcessLaunch() {
        val binary = script("runtime", "exit 0")
        var launches = 0
        val engine = GfVpnV2Engine(
            binaries = {
                Thread.currentThread().interrupt()
                binary
            },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            processStarter = {
                launches++
                throw AssertionError("cancelled startup launched a process")
            },
        )
        try {
            assertThrows(IllegalStateException::class.java) {
                engine.start(GfVpnV2Engine.configJson(listOf(vless)))
            }
            assertEquals(0, launches)
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(Files.exists(tempDir.resolve("work")))
        } finally {
            Thread.interrupted()
            engine.closeOwnedProcess()
        }
    }

    @Test
    fun failedDirectoryCleanupBeforeLaunchRetainsOwnershipUntilRetried() {
        val binary = script("runtime", "exit 0")
        val work = tempDir.resolve("work")
        var launches = 0
        var removals = 0
        val observation = GfVpnRemovalObservation { directory ->
            removals++
            if (removals == 1) throw IOException("removal failed")
            Files.deleteIfExists(directory.resolve("config.json"))
            Files.deleteIfExists(directory)
        }
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = work,
            latencyProbe = GfVpnLatencyProbe { 1L },
            processStarter = {
                launches++
                throw IOException("launch failed")
            },
            removeDirectory = observation::remove,
        )
        val config = GfVpnV2Engine.configJson(listOf(vless, hy2))
        assertThrows(IllegalStateException::class.java) { engine.start(config) }
        assertEquals(1, launches)
        assertTrue(Files.list(work).use { it.findAny().isPresent })
        assertEquals(GfVpnRemovalObservation.Outcome.IO_OTHER, observation.first)
        assertThrows(IllegalStateException::class.java) { engine.start(config) }
        assertEquals(1, launches)
        engine.closeOwnedProcess()
        assertEquals(2, removals)
        assertTrue(Files.list(work).use { it.findAny().isEmpty })
        assertEquals(GfVpnRemovalObservation.Outcome.IO_OTHER, observation.first)
    }

    @Test
    fun stopExceptionRetainsOwnershipForAnotherCleanupAttempt() {
        val binary = script("runtime", "exit 0")
        val process = object : Process() {
            var alive = true
            var firstStatus = true
            var firstStop = true
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun isAlive(): Boolean {
                if (firstStatus) {
                    firstStatus = false
                    throw IllegalStateException("status unavailable")
                }
                return alive
            }
            override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
            override fun waitFor(): Int = exitValue()
            override fun destroy() {
                if (firstStop) {
                    firstStop = false
                    throw IllegalStateException("stop failed")
                }
                alive = false
            }
        }
        var launches = 0
        val observation = GfVpnRemovalObservation()
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            processStarter = {
                launches++
                process
            },
            removeDirectory = observation::remove,
        )
        assertThrows(IllegalStateException::class.java) {
            engine.start(GfVpnV2Engine.configJson(listOf(vless, hy2)))
        }
        assertEquals(1, launches)
        assertTrue(process.alive)
        assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isPresent })
        assertEquals(GfVpnRemovalObservation.Outcome.NOT_ENTERED, observation.first)
        engine.closeOwnedProcess()
        assertFalse(process.alive)
        assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isEmpty })
        assertEquals(GfVpnRemovalObservation.Outcome.RETURNED, observation.first)
    }

    @Test
    fun observesOnlyTheFirstRemovalOfAnOwnedDirectory() {
        val directory = Files.createDirectories(tempDir.resolve("owned").resolve("nested")).parent
        Files.writeString(directory.resolve("nested").resolve("fixture"), "delete")
        val sentinel = Files.writeString(tempDir.resolve("other"), "keep")
        val denied = UncheckedIOException(AccessDeniedException("fixture"))
        var fail = true
        val observation = GfVpnRemovalObservation {
            if (fail) throw denied
            removeGfVpnRuntimeDirectory(it)
        }
        assertSame(denied, assertThrows(UncheckedIOException::class.java) { observation.remove(directory) })
        assertEquals(GfVpnRemovalObservation.Outcome.IO_DENIED, observation.first)
        fail = false
        observation.remove(directory)
        assertEquals(GfVpnRemovalObservation.Outcome.IO_DENIED, observation.first)
        assertFalse(Files.exists(directory))
        assertEquals("keep", Files.readString(sentinel))
    }

    @Test
    fun failedStopRetainsOwnershipAndDoesNotTryAnotherNode() {
        val binary = script("runtime", "exit 0")
        val process = object : Process() {
            var alive = true
            var canStop = false
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun isAlive() = alive
            override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
            override fun waitFor(): Int = exitValue()
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
            override fun destroy() {
                if (canStop) alive = false
            }
            override fun destroyForcibly(): Process {
                destroy()
                return this
            }
        }
        var launches = 0
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            startupTimeoutMs = 1,
            shutdownTimeoutMs = 1,
            processStarter = {
                launches++
                process
            },
        )
        assertThrows(IllegalStateException::class.java) {
            engine.start(GfVpnV2Engine.configJson(listOf(vless, hy2)))
        }
        assertEquals(1, launches)
        assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isPresent })
        assertThrows(IllegalStateException::class.java) { engine.closeOwnedProcess() }
        process.canStop = true
        engine.closeOwnedProcess()
        assertFalse(process.isAlive())
        assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isEmpty })
    }

    @Test
    fun interruptedCleanupStillStopsRuntimeAndDoesNotTryAnotherNode() {
        val binary = script("runtime", "exit 0")
        val process = object : Process() {
            var alive = true
            var interruptedOnce = false
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun isAlive() = alive
            override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
            override fun waitFor(): Int = exitValue()
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                if (!interruptedOnce) {
                    interruptedOnce = true
                    throw InterruptedException()
                }
                return !alive
            }
            override fun destroy() = Unit
            override fun destroyForcibly(): Process {
                alive = false
                return this
            }
        }
        var launches = 0
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            startupTimeoutMs = 1,
            shutdownTimeoutMs = 1,
            processStarter = {
                launches++
                process
            },
        )
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                engine.start(GfVpnV2Engine.configJson(listOf(vless, hy2)))
            }
            assertTrue(failure.message.orEmpty().contains("прерван"))
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(process.isAlive())
            assertEquals(1, launches)
            assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isEmpty })
        } finally {
            Thread.interrupted()
            engine.closeOwnedProcess()
        }
    }

    @Test
    fun interruptedStartupWithFailedCleanupRetainsOwnershipAndInterrupt() {
        val binary = script("runtime", "exit 0")
        val process = object : Process() {
            var alive = true
            var canStop = false
            override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
            override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
            override fun getOutputStream() = ByteArrayOutputStream()
            override fun isAlive() = alive
            override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
            override fun waitFor(): Int = exitValue()
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
            override fun destroy() {
                if (canStop) alive = false
            }
            override fun destroyForcibly(): Process {
                destroy()
                return this
            }
        }
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            startupTimeoutMs = 3_000,
            shutdownTimeoutMs = 1,
            processStarter = {
                Thread.currentThread().interrupt()
                process
            },
        )
        try {
            val failure = assertThrows(IllegalStateException::class.java) {
                engine.start(GfVpnV2Engine.configJson(listOf(vless)))
            }
            assertTrue(failure.message.orEmpty().contains("остановить"))
            assertTrue(Thread.currentThread().isInterrupted)
            assertTrue(process.isAlive())
            assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isPresent })
        } finally {
            Thread.interrupted()
            process.canStop = true
            engine.closeOwnedProcess()
        }
        assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isEmpty })
    }

    @Test
    fun runtimeThatExitsReportsItsCodeWithoutExposingOutputAndCleansUp() {
        val failing = script("xray", "echo 'password=private-value' ; exit 3")
        val failure = assertThrows(IllegalStateException::class.java) {
            engine({ failing }).start(GfVpnV2Engine.configJson(listOf(vless)))
        }
        assertTrue(failure.message!!.contains("код 3"), failure.message)
        assertFalse(failure.message!!.contains("private-value"), failure.message)
        Files.list(tempDir.resolve("work")).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun runtimeThatExitsSilentlyReportsExitCode() {
        val failing = script("xray", "exit 7")
        val failure = assertThrows(IllegalStateException::class.java) {
            engine({ failing }).start(GfVpnV2Engine.configJson(listOf(vless)))
        }
        assertTrue(failure.message!!.contains("7"), failure.message)
    }

    @Test
    fun runtimeThatNeverListensTimesOutAndIsKilledEvenIfItIgnoresTerm() {
        val stubborn = script("xray", "trap '' TERM\nwhile true; do sleep 1; done")
        val failure = assertThrows(IllegalStateException::class.java) {
            engine({ stubborn }, startupTimeoutMs = 400, shutdownTimeoutMs = 200)
                .start(GfVpnV2Engine.configJson(listOf(vless)))
        }
        assertTrue(failure.message!!.contains("SOCKS5"), failure.message)
    }

    @Test
    fun missingRuntimeFailsOverToNextCandidate() {
        val xray = GfVpnRuntimeConfigsTest.binary("ozero.gfvpn.xray", "xray")
        assumeTrue(xray != null, "Xray runtime is staged only on Linux x64")
        val probe = GfVpnLatencyProbe { node -> if (node.protocol == GfVpnProtocol.HYSTERIA2) 1L else 50L }
        val engine = engine({ kind ->
            if (kind ==
                GfVpnRuntimeKind.XRAY
            ) {
                xray
            } else {
                null
            }
        }, probe, startupTimeoutMs = 15_000)
        val session = engine.start(GfVpnV2Engine.configJson(listOf(hy2, vless)))
        try {
            assertEquals("DE one", engine.activeNode?.name)
            assertTrue(session.isAlive())
            assertTrue(GfVpnV2Engine.probeAuthenticatedSocks(session.port, session.socksCredentials!!))
        } finally {
            session.close()
        }
        assertNull(engine.activeNode)
        session.onExit!!.toCompletableFuture().get(5, TimeUnit.SECONDS)
        assertFalse(session.isAlive())
        Files.list(tempDir.resolve("work")).use { assertEquals(0L, it.count()) }
    }

    @Test
    fun allCandidatesFailingReportsLastReason() {
        val failure = assertThrows(IllegalStateException::class.java) {
            engine({ null }).start(GfVpnV2Engine.configJson(listOf(hy2, vless)))
        }
        assertTrue(failure.message!!.startsWith("Не удалось подключиться"), failure.message)
        val notExecutable = tempDir.resolve("plain").also { Files.writeString(it, "x") }
        assertThrows(IllegalStateException::class.java) {
            engine({ notExecutable }).start(GfVpnV2Engine.configJson(listOf(vless)))
        }
        assertThrows(IllegalStateException::class.java) {
            engine({ tempDir }).start(GfVpnV2Engine.configJson(listOf(vless)))
        }
    }

    @Test
    fun overallBudgetStopsUnreadyRuntimeAndLogsOnlySafeStages() {
        val binary = script("budget-runtime", "exec /bin/sleep 30")
        val messages = mutableListOf<String>()
        var launches = 0
        var process: Process? = null
        val engine = GfVpnV2Engine(
            binaries = { binary },
            workingRoot = tempDir.resolve("work"),
            latencyProbe = GfVpnLatencyProbe { 1L },
            startupTimeoutMs = 5_000,
            overallStartupTimeoutMs = 1_500,
            processStarter = { builder ->
                launches++
                builder.start().also { process = it }
            },
            record = messages::add,
        )
        val started = System.nanoTime()
        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start(GfVpnV2Engine.configJson(listOf(vless, hy2)))
        }
        assertTrue(failure.message.orEmpty().contains("общее время"))
        assertEquals(1, launches)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 10_000)
        assertFalse(checkNotNull(process).isAlive)
        assertNull(engine.activeNode)
        assertTrue(Files.list(tempDir.resolve("work")).use { it.findAny().isEmpty })
        assertTrue(messages.any { it == "ranking started" })
        assertTrue(messages.any { it == "attempt=1 runtime=xray" })
        assertTrue(messages.any { it == "startup deadline reached" })
        assertTrue(messages.any { it == "cleanup completed" })
        assertTrue(messages.none { it.contains("127.0.0.1") || it.contains(uuid) || it.contains("DE one") })
    }

    @Test
    fun attemptsAreBounded() {
        val counter = AtomicReference(0)
        val failing = script("xray", "exit 1")
        val links = (1..4).map { "vless://$uuid@127.0.0.1:$it?type=tcp#n$it" }
        assertThrows(IllegalStateException::class.java) {
            engine({
                counter.updateAndGet { it + 1 }
                failing
            }, maxAttempts = 2).start(GfVpnV2Engine.configJson(links))
        }
        assertEquals(2, counter.get())
    }

    @Test
    fun selectionWithoutMatchesAndUnreachableNodesFailBeforeStarting() {
        assertThrows(IllegalStateException::class.java) {
            engine({ null }).start(GfVpnV2Engine.configJson(listOf(vless), "country:JP"))
        }
        assertThrows(IllegalStateException::class.java) {
            engine({ null }, probe = { null }).start(GfVpnV2Engine.configJson(listOf(vless, hy2)))
        }
    }

    @Test
    fun invalidConfigsAreRejected() {
        val engine = engine({ null })
        listOf(
            "not json",
            "{}",
            "{\"links\":[]}",
            "{\"links\":[\"ss://x\", 5]}",
            "{\"links\":[\"" + "a".repeat(4 * 1024 * 1024) + "\"]}",
        ).forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { engine.start(config) }
        }
        assertThrows(IllegalArgumentException::class.java) { engine({ null }, startupTimeoutMs = 0) }
        assertThrows(IllegalArgumentException::class.java) { engine({ null }, shutdownTimeoutMs = 700_000) }
        assertThrows(IllegalArgumentException::class.java) { engine({ null }, maxAttempts = 0) }
        assertEquals("GFVPN", engine.id)
    }

    @Test
    fun interruptedStartStopsTheRuntime() {
        val waiting = script("xray", "while true; do sleep 1; done")
        val result = CompletableFuture<Throwable>()
        val thread = Thread {
            try {
                engine({ waiting }, startupTimeoutMs = 30_000).start(GfVpnV2Engine.configJson(listOf(vless)))
                result.complete(null)
            } catch (failure: Throwable) {
                result.complete(failure)
            }
        }
        thread.start()
        Thread.sleep(500)
        thread.interrupt()
        val failure = result.get(10, TimeUnit.SECONDS)
        assertTrue(failure is IllegalStateException && failure.message!!.contains("прерван"), failure.toString())
    }

    @Test
    fun socksProbeRejectsNonSocksAndWrongCredentials() {
        val creds = ru.ozero.desktop.vpn.core.SocksCredentials("u", "p")
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertFalse(GfVpnV2Engine.probeAuthenticatedSocks(closed, creds))
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val replies = listOf(byteArrayOf(5, 0), byteArrayOf(4, 2), byteArrayOf(5), byteArrayOf(5, 2, 1, 1))
            val serverThread = Thread {
                replies.forEach { reply ->
                    runCatching {
                        server.accept().use { socket ->
                            socket.getInputStream().readNBytes(3)
                            socket.getOutputStream().write(reply)
                            socket.getOutputStream().flush()
                            if (reply.size > 2) socket.getInputStream().readNBytes(5)
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            repeat(replies.size) { assertFalse(GfVpnV2Engine.probeAuthenticatedSocks(server.localPort, creds)) }
            serverThread.join(5_000)
        }
    }
}

internal class GfVpnRemovalObservation(private val delete: (Path) -> Unit = { removeGfVpnRuntimeDirectory(it) }) {
    enum class Outcome { NOT_ENTERED, ENTERED, RETURNED, IO_DENIED, IO_OTHER, OTHER }

    var first = Outcome.NOT_ENTERED
        private set

    fun remove(directory: Path) {
        if (first != Outcome.NOT_ENTERED) return delete(directory)
        first = Outcome.ENTERED
        try {
            delete(directory)
            first = Outcome.RETURNED
        } catch (failure: Exception) {
            first = when (if (failure is UncheckedIOException) failure.cause else failure) {
                is AccessDeniedException -> Outcome.IO_DENIED
                is IOException -> Outcome.IO_OTHER
                else -> Outcome.OTHER
            }
            throw failure
        }
    }
}
