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
        val runtime = fakeRuntime(process) {
            process.finish(1)
            true
        }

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

    private fun engine(runtime: OperaDesktopRuntime, startupTimeoutMs: Long = 250): OperaDesktopEngine {
        val binary = Files.createFile(directory.resolve("opera-proxy"))
        return OperaDesktopEngine(binary, workingRoot(), startupTimeoutMs, runtime)
    }

    private fun workingRoot(): Path = directory.resolve("runtime-data").also { Files.createDirectories(it) }

    private fun fakeRuntime(process: FakeProcess, socksReady: (Int) -> Boolean) = OperaDesktopRuntime(
        launch = { _, _ -> process },
        reserveEphemeralPort = { 43123 },
        isSocks5Ready = socksReady,
        nanoTime = { clockNanos },
        sleep = { millis -> clockNanos += TimeUnit.MILLISECONDS.toNanos(millis) },
        stopProcess = { running ->
            if (running.isAlive) running.destroy()
            check(!running.isAlive)
        },
        isWindows = { true },
        isSupportedPlatform = { true },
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
