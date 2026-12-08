package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxProcessTest {
    @Test
    fun `stop cancels validation without waiting for the startup lock`(@TempDir temporaryDirectory: Path) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val validationStarted = CountDownLatch(1)
        val processStarts = AtomicInteger()
        val validationProcess = BlockingValidationProcess(validationStarted)
        val runtime = DesktopSingboxProcess(
            executable = executable,
            startupTimeoutSeconds = 30,
            shutdownTimeoutSeconds = 1,
            processStarter = { builder ->
                processStarts.incrementAndGet()
                check(builder.command().contains("check"))
                validationProcess
            },
        )

        val startup = CompletableFuture.supplyAsync { runtime.start("{}", privateDirectory) }
        assertTrue(validationStarted.await(5, TimeUnit.SECONDS))

        val stopStarted = System.nanoTime()
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        val stopDurationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStarted)

        assertTrue(stopDurationMs < 1000, "stop took ${stopDurationMs}ms while validation was blocked")
        assertEquals(DesktopSingboxProcess.State.Stopped, startup.get(5, TimeUnit.SECONDS))
        assertEquals(1, processStarts.get())
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }

    @Test
    fun `process becomes active only after the configured readiness probe succeeds`(@TempDir temporaryDirectory: Path) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val runningProcess = ControlledProcess()
        val probeCalls = AtomicInteger()
        val runtime = DesktopSingboxProcess(
            executable = executable,
            processStarter = { builder ->
                if (builder.command().contains("check")) ExitedProcess(0) else runningProcess
            },
        )

        try {
            val state = runtime.start("{}", privateDirectory, readinessProbe = { probeCalls.incrementAndGet() >= 3 })

            assertTrue(
                state is DesktopSingboxProcess.State.ProcessRunning,
                "process should remain active after the configured readiness probe succeeds, got $state",
            )
            assertEquals(3, probeCalls.get())
            assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
            assertFalse(runningProcess.isAlive)
            assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
        } finally {
            runtime.stop()
        }
    }

    @Test
    fun `readiness timeout terminates the owned process and deletes its config`(@TempDir temporaryDirectory: Path) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val runningProcess = ControlledProcess()
        val runtime = DesktopSingboxProcess(
            executable = executable,
            shutdownTimeoutSeconds = 1,
            processStarter = { builder ->
                if (builder.command().contains("check")) ExitedProcess(0) else runningProcess
            },
        )

        val state = runtime.start("{}", privateDirectory, readinessProbe = { false }, readinessTimeoutMillis = 20)

        assertTrue(state is DesktopSingboxProcess.State.Failed)
        assertFalse(runningProcess.isAlive)
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }

    private class BlockingValidationProcess(private val started: CountDownLatch) : Process() {
        private val finished = CountDownLatch(1)

        @Volatile
        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())

        override fun waitFor(): Int {
            finished.await()
            return exitValue()
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            started.countDown()
            return finished.await(timeout, unit)
        }

        override fun exitValue(): Int {
            check(!alive) { "process is still running" }
            return 143
        }

        override fun destroy() {
            alive = false
            finished.countDown()
        }

        override fun destroyForcibly(): Process {
            destroy()
            return this
        }

        override fun isAlive(): Boolean = alive
    }

    private class ExitedProcess(private val result: Int) : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = result
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = result
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class ControlledProcess : Process() {
        private val finished = CountDownLatch(1)

        @Volatile
        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            finished.await()
            return exitValue()
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished.await(timeout, unit)

        override fun exitValue(): Int = if (alive) error("process is still running") else 0
        override fun pid(): Long = 1
        override fun destroy() {
            alive = false
            finished.countDown()
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = alive
    }
}
