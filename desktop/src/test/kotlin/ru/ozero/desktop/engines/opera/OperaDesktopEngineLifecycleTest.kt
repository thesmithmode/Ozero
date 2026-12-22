package ru.ozero.desktop.engines.opera

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class OperaDesktopEngineLifecycleTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `startup failure stops process and removes session files`() {
        val process = FakeProcess().apply { finish(1) }
        val runtime = fakeRuntime(process, socksReady = { false })
        val engine = engine(runtime)

        assertThrows(IllegalStateException::class.java) { engine.start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        assertFalse(process.isAlive)
        assertEquals(1, process.exitValue())
    }

    @Test
    fun `readiness timeout stops process and removes session files`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = { false })
        val engine = engine(runtime, startupTimeoutMs = 250)

        assertThrows(IllegalStateException::class.java) { engine.start("{}") }

        assertFalse(process.isAlive)
        assertEquals(1, process.destroyCalls)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `rejects ready endpoint after process exits during probe`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = {
            process.finish(1)
            true
        })

        assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `close stops process and deletes working directory and pinned server file`() {
        val process = FakeProcess()
        val engine = engine(fakeRuntime(process, socksReady = { true }))
        val session = engine.start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")

        assertTrue(Files.list(workingRoot()).use { it.count() >= 2 })
        session.close()

        assertFalse(process.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `failed startup cleanup retains process and files until the next start retries`() {
        val first = FakeProcess()
        val second = FakeProcess()
        var launches = 0
        var stopAttempts = 0
        var clock = 0L
        val runtime = OperaDesktopRuntime(
            launch = { _, _ -> if (++launches == 1) first else second },
            reserveEphemeralPort = { 43123 },
            isSocks5Ready = { launches > 1 },
            nanoTime = { clock },
            sleep = { clock += TimeUnit.MILLISECONDS.toNanos(it) },
            stopProcess = {
                if (++stopAttempts == 1) error("stop temporarily failed")
                it.destroy()
            },
            isWindows = { true },
            isSupportedPlatform = { true },
        )
        val engine = engine(runtime)
        val failure = assertThrows(IllegalStateException::class.java) {
            engine.start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")
        }
        assertTrue(failure.cause!!.suppressed.isNotEmpty())
        assertTrue(first.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isPresent })

        engine.start("{}").close()

        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `default command binds loopback and uses configured fastest selection without discovery file`() {
        val process = FakeProcess()
        var command: List<String>? = null
        val runtime = fakeRuntime(
            process,
            socksReady = { true },
            onLaunch = { launched, _ -> command = launched },
        )

        engine(runtime).start("{}").close()

        val arguments = requireNotNull(command)
        assertTrue(arguments.containsAll(listOf("-bind-address", "127.0.0.1:43123", "-socks-mode")))
        assertTrue(arguments.containsAll(listOf("-country", "EU", "-server-selection", "fastest")))
        assertFalse(arguments.contains("-bootstrap-dns"))
        assertFalse(arguments.contains("-discover-csv"))
    }

    @Test
    fun `custom server writes discovery csv and alternate bootstrap arguments`() {
        val process = FakeProcess()
        var command: List<String>? = null
        val runtime = fakeRuntime(
            process,
            socksReady = { true },
            onLaunch = { launched, _ -> command = launched },
        )
        val config = """
            {
              "region":"AS",
              "selection":"random",
              "alternateBootstrap":true,
              "serverAddress":"vpn.example,198.51.100.8:443"
            }
        """.trimIndent()
        val session = engine(runtime).start(config)

        val arguments = requireNotNull(command)
        assertTrue(arguments.containsAll(listOf("-country", "AS", "-server-selection", "first")))
        assertTrue(arguments.contains("-bootstrap-dns"))
        assertTrue(arguments.contains("https://example.com/"))
        val csvPath = Path.of(arguments[arguments.indexOf("-discover-csv") + 1])
        assertEquals(
            "country_code,host,ip_address,port\nAS,vpn.example,198.51.100.8,443\n",
            Files.readString(csvPath),
        )
        assertTrue(Files.exists(csvPath))

        session.close()

        assertFalse(Files.exists(csvPath))
        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `unsupported runtime is rejected before creating session files`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = { true }, supported = false)

        assertThrows(IllegalArgumentException::class.java) { engine(runtime).start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        assertEquals(0, process.destroyCalls)
    }

    @Test
    fun `port reservation failure cleans the created working directory`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(process, socksReady = { true }, reservePort = { error("no free port") })

        assertThrows(IllegalStateException::class.java) { engine(runtime).start("{}") }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
    }

    @Test
    fun `launch failure removes pinned server csv and working directory`() {
        val process = FakeProcess()
        val runtime = fakeRuntime(
            process,
            socksReady = { true },
            launchFailure = IllegalStateException("launcher unavailable"),
        )

        assertThrows(IllegalStateException::class.java) {
            engine(runtime).start("""{"serverAddress":"vpn.example,198.51.100.8:443"}""")
        }

        assertTrue(Files.list(workingRoot()).use { it.findAny().isEmpty })
        assertEquals(0, process.destroyCalls)
    }

    private fun engine(runtime: OperaDesktopRuntime, startupTimeoutMs: Long = 250): OperaDesktopEngine {
        val binary = Files.createFile(directory.resolve("opera-proxy"))
        return OperaDesktopEngine(binary, workingRoot(), startupTimeoutMs, runtime)
    }

    private fun workingRoot(): Path = directory.resolve("runtime-data").also { Files.createDirectories(it) }

    private fun fakeRuntime(
        process: FakeProcess,
        socksReady: (Int) -> Boolean,
        onLaunch: (List<String>, Path) -> Unit = { _, _ -> },
        supported: Boolean = true,
        reservePort: () -> Int = { 43123 },
        launchFailure: Exception? = null,
    ) = OperaDesktopRuntime(
        launch = { command, workDir ->
            onLaunch(command, workDir)
            launchFailure?.let { throw it }
            process
        },
        reserveEphemeralPort = reservePort,
        isSocks5Ready = socksReady,
        nanoTime = { clockNanos },
        sleep = { millis -> clockNanos += TimeUnit.MILLISECONDS.toNanos(millis) },
        stopProcess = { running ->
            if (running.isAlive) running.destroy()
            check(!running.isAlive)
        },
        isWindows = { true },
        isSupportedPlatform = { supported },
    )

    private var clockNanos = 0L

    private class FakeProcess : Process() {
        private val exit = CompletableFuture<Process>()
        private var alive = true
        private var exitCode = 0
        var destroyCalls = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else exitCode
        override fun destroy() {
            destroyCalls++
            finish(0)
        }
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process {
            finish(137)
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
        override fun onExit(): CompletableFuture<Process> = exit

        fun finish(code: Int) {
            alive = false
            exitCode = code
            exit.complete(this)
        }
    }
}
