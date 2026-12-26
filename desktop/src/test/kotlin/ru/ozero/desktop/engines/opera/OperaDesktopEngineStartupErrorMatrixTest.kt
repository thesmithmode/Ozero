package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.settings.DesktopLogStore

class OperaDesktopEngineStartupErrorMatrixTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `missing binary fails preflight without launching or creating a workspace`() {
        var launches = 0
        val engine = engine(
            binary = directory.resolve("missing-opera"),
            runtime = runtime(FakeProcess(), onLaunch = { launches++ }),
        )

        assertThrows(IllegalStateException::class.java) { engine.start("{}") }

        assertEquals(0, launches)
        assertFalse(Files.exists(workingRoot()))
    }

    @Test
    fun `non executable binary fails preflight on POSIX without launching`() {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val binary = Files.createFile(directory.resolve("opera-not-executable"))
        Files.setPosixFilePermissions(binary, setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        var launches = 0
        val engine = engine(binary, runtime(FakeProcess(), isWindows = false, onLaunch = { launches++ }))

        assertThrows(IllegalStateException::class.java) { engine.start("{}") }

        assertEquals(0, launches)
        assertFalse(Files.exists(workingRoot()))
    }

    @Test
    fun `malformed configuration and invalid pinned endpoint fail before launch`() {
        val process = FakeProcess()
        var launches = 0
        val engine = engine(runtime(process, onLaunch = { launches++ }))

        assertThrows(RuntimeException::class.java) { engine.start("{") }
        assertThrows(IllegalArgumentException::class.java) {
            engine.start("""{"serverAddress":"vpn.example,192.0.2.999:443"}""")
        }

        assertEquals(0, launches)
        assertFalse(Files.exists(workingRoot()))
    }

    @Test
    fun `readiness probe failure remains the cause of the bounded startup failure`() {
        val process = FakeProcess()
        var now = 0L
        val probeFailure = IllegalStateException("synthetic SOCKS probe failure")
        val runtime = runtime(
            process,
            socksReady = { throw probeFailure },
            now = { now },
            sleep = { now += it * 1_000_000L },
        )

        val failure = assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }

        assertEquals("Opera desktop process failed to become ready", failure.message)
        assertSame(probeFailure, failure.cause?.cause)
        assertFalse(process.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `late CSV SOCKS success or expired publication budget retires the process and files`() {
        val binary = Files.createFile(directory.resolve("opera-proxy"))
        val deadline = TimeUnit.MILLISECONDS.toNanos(STARTUP_TIMEOUT_MS)
        for (lateProbe in listOf(true, false)) {
            var now = 0L
            val events = mutableListOf<String>()
            val process = FakeProcess()
            val runtime = runtime(
                process,
                socksReady = {
                    if (lateProbe) now = deadline + 1
                    true
                },
                now = { now },
                sleep = { error("A completed probe must not sleep past the deadline") },
                record = { _, message ->
                    events.add(message)
                    if ("event=SOCKS_READY " in message) now = deadline
                },
            )
            assertThrows(IllegalStateException::class.java) {
                engine(binary, runtime).start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")
            }
            val expected = if (lateProbe) "SOCKS_TIMEOUT" else "STARTUP_TIMEOUT"
            assertTrue(events.any { "event=$expected " in it })
            assertEquals(!lateProbe, events.any { "event=SOCKS_READY " in it })
            assertFalse(process.isAlive)
            assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        }
    }

    @Test
    fun `discovery failure remains visible through the desktop log sanitizer`() {
        val store = DesktopLogStore(directory.resolve("opera.log"))
        val diagnostics = OperaStartupDiagnostics(
            record = { level, message -> store.append(level, "OPERA", message) },
            nanoTime = { 0L },
        )
        diagnostics.exited(12)
        assertTrue(
            store.readRecent().single().endsWith(
                "WARN [OPERA] startup event=DISCOVER_SELECT_FAILED elapsedMs=0 exitCode=12",
            ),
        )
    }

    @Test
    fun `native fatal output and later exit code remain distinct without raw listener details`() {
        val store = DesktopLogStore(directory.resolve("opera.log"))
        val diagnostics = OperaStartupDiagnostics(
            record = { level, message -> store.append(level, "OPERA", message) },
            nanoTime = { 0L },
        )
        repeat(2) {
            diagnostics.accept(
                "MAIN    : 2026/12/24 12:00:00 main.go:1139: CRITICAL Server terminated with a fatal error: " +
                    "listen tcp 127.0.0.1:43123: address already in use",
            )
        }
        diagnostics.exited(16)
        val events = store.readRecent().map { it.substringAfter("[OPERA] ") }
        assertEquals(
            listOf(
                "startup event=SERVER_FAILED elapsedMs=0",
                "startup event=LISTEN_FAILED elapsedMs=0 exitCode=16",
            ),
            events,
        )
    }

    @Test
    fun `early child exit drains final classified failure before retry decision`() {
        val gate = CountDownLatch(1)
        val message = "MAIN    : 2026/12/24 12:00:00 main.go:1909: CRITICAL " +
            "All attempts for action \"anonymous registration\" have failed. Last error: " +
            "API responded with error message: code=801, msg=\"fixture-secret\"\n"
        val bytes = ByteArrayInputStream(message.toByteArray())
        val delayed = object : InputStream() {
            override fun read(): Int {
                check(gate.await(5, TimeUnit.SECONDS))
                return bytes.read()
            }
        }
        val process = FakeProcess(delayed).apply { finish(9) }
        val now = AtomicLong(0)
        val events = CopyOnWriteArrayList<String>()
        val runtime = OperaDesktopRuntime(
            launch = { _, _ -> process },
            reserveEphemeralPort = { 43_123 },
            isSocks5Ready = { error("An exited process must not be probed") },
            nanoTime = now::get,
            sleep = {},
            stopProcess = {
                gate.countDown()
                now.set(TimeUnit.SECONDS.toNanos(1))
            },
            isWindows = { true },
            isSupportedPlatform = { true },
            record = { _, messageText -> events += messageText },
        )
        assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }
        assertEquals(1, events.count { it == "startup stage=REGISTER category=API" })
        assertTrue(events.any { "event=REGISTER_FAILED" in it })
        assertFalse(events.any { "fixture-secret" in it || "801" in it })
    }

    @Test
    fun `readiness interruption is preserved and process workspace is cleaned`() {
        val process = FakeProcess()
        val interrupted = InterruptedException("probe interrupted")
        val runtime = runtime(process, socksReady = { throw interrupted })

        val failure = try {
            assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }.also {
                assertTrue(Thread.currentThread().isInterrupted)
            }
        } finally {
            Thread.interrupted()
        }

        assertTrue(failure.cause === interrupted)
        assertFalse(process.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `failed startup cleanup keeps the exact child instead of retrying an occupied port`() {
        val process = FakeProcess()
        var launches = 0
        var stops = 0
        val runtime = OperaDesktopRuntime(
            launch = { _, _ ->
                launches++
                process
            },
            reserveEphemeralPort = { 43_123 },
            isSocks5Ready = { throw InterruptedException("cancelled") },
            nanoTime = { 0L },
            sleep = {},
            stopProcess = {
                stops++
                if (stops == 1) error("stop pending")
                it.destroy()
            },
            isWindows = { true },
            isSupportedPlatform = { true },
            isPortTaken = { true },
        )
        val engine = engine(runtime)
        try {
            assertThrows(IllegalStateException::class.java) { engine.start("{}") }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertEquals(1, launches)
        assertTrue(process.isAlive)
        assertEquals(1, stops)
        engine.close()
        assertFalse(process.isAlive)
        assertEquals(2, stops)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `process exit before first probe is reported without probing`() {
        val process = FakeProcess().apply { finish(17) }
        var probes = 0
        val runtime = runtime(process, socksReady = {
            probes++
            true
        })

        assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }

        assertEquals(0, probes)
        assertEquals(17, process.exitValue())
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    private fun engine(runtime: OperaDesktopRuntime): OperaDesktopEngine =
        engine(Files.createFile(directory.resolve("opera-proxy")), runtime)

    private fun engine(binary: Path, runtime: OperaDesktopRuntime): OperaDesktopEngine =
        OperaDesktopEngine(binary, workingRoot(), STARTUP_TIMEOUT_MS, runtime)

    private fun workingRoot(): Path = directory.resolve("runtime-data")

    private fun runtime(
        process: FakeProcess,
        isWindows: Boolean = true,
        socksReady: (Int) -> Boolean = { true },
        onLaunch: () -> Unit = {},
        now: () -> Long = { 0L },
        sleep: (Long) -> Unit = {},
        record: (DesktopLogStore.Level, String) -> Unit = { _, _ -> },
    ) = OperaDesktopRuntime(
        launch = { _, _ ->
            onLaunch()
            process
        },
        reserveEphemeralPort = { 43_123 },
        isSocks5Ready = socksReady,
        nanoTime = now,
        sleep = sleep,
        stopProcess = { child ->
            if (child.isAlive) child.destroy()
            check(!child.isAlive)
        },
        isWindows = { isWindows },
        isSupportedPlatform = { true },
        record = record,
    )

    private class FakeProcess(private val input: InputStream = ByteArrayInputStream(byteArrayOf())) : Process() {
        private val exit = CompletableFuture<Process>()
        private var alive = true
        private var code = 0

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitValue()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else code
        override fun destroy() = finish(0)
        override fun destroyForcibly(): Process = this.also { finish(137) }
        override fun isAlive(): Boolean = alive
        override fun onExit(): CompletableFuture<Process> = exit

        fun finish(exitCode: Int) {
            alive = false
            code = exitCode
            exit.complete(this)
        }
    }

    private companion object {
        const val STARTUP_TIMEOUT_MS = 250L
    }
}
