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
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxProcessFailedTerminationRetryTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `failed forced termination retains process and config for a successful retry`() {
        val executable = Files.writeString(temp.resolve("sing-box"), "fake executable")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temp.resolve("private"))
        val child = ResistantThenStoppableProcess()
        var config: Path? = null
        val runtime = DesktopSingboxProcess(
            executable = executable,
            shutdownTimeoutSeconds = 1,
            processStarter = { builder ->
                val configArgument = builder.command().windowed(2).first { it[0] == "-c" }[1]
                if (builder.command().contains("check")) {
                    config = Path.of(configArgument)
                    ExitedProcess(0)
                } else {
                    child
                }
            },
        )

        assertTrue(
            runtime.start("{}", privateDirectory, readinessProbe = { true }) is
                DesktopSingboxProcess.State.ProcessRunning,
        )
        val savedConfig = requireNotNull(config)
        assertTrue(Files.isRegularFile(savedConfig))
        assertEquals(1, child.timedWaitCalls)

        val firstStop = runtime.stop()

        assertTrue(firstStop is DesktopSingboxProcess.State.Failed)
        assertEquals(1, child.normalDestroyCalls)
        assertEquals(1, child.forceDestroyCalls)
        assertEquals(3, child.timedWaitCalls)
        assertTrue(child.isAlive)
        assertTrue(Files.isRegularFile(savedConfig), "config must remain while its child is alive")

        assertEquals(firstStop, runtime.start("replacement", privateDirectory))
        assertEquals("{}", Files.readString(savedConfig))
        val retry = runtime.stop()

        assertEquals(DesktopSingboxProcess.State.Stopped, retry)
        assertTrue(child.normalDestroyCalls + child.forceDestroyCalls >= 3)
        assertTrue(child.timedWaitCalls >= 4)
        assertFalse(child.isAlive)
        assertFalse(Files.exists(savedConfig))
    }

    @Test
    fun `late process after stop failure is retained for cleanup retry`() {
        val executable = Files.writeString(temp.resolve("sing-box-race"), "fake executable")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temp.resolve("private-race"))
        val starterEntered = CountDownLatch(1)
        val releaseStarter = CountDownLatch(1)
        val child = ResistantThenStoppableProcess()
        var config: Path? = null
        val runtime = DesktopSingboxProcess(
            executable = executable,
            shutdownTimeoutSeconds = 1,
            processStarter = { builder ->
                val configArgument = builder.command().windowed(2).first { it[0] == "-c" }[1]
                if (builder.command().contains("check")) {
                    config = Path.of(configArgument)
                    ExitedProcess(0)
                } else {
                    starterEntered.countDown()
                    check(releaseStarter.await(5, TimeUnit.SECONDS))
                    child
                }
            },
        )

        val startup = CompletableFuture.supplyAsync {
            runtime.start("{}", privateDirectory, readinessProbe = { true })
        }
        try {
            assertTrue(starterEntered.await(5, TimeUnit.SECONDS))
            assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
            releaseStarter.countDown()

            val lateResult = startup.get(5, TimeUnit.SECONDS)
            assertTrue(lateResult is DesktopSingboxProcess.State.Failed)
            assertTrue(runtime.state() is DesktopSingboxProcess.State.Failed)
            assertTrue(child.isAlive)
            val savedConfig = requireNotNull(config)
            assertTrue(Files.isRegularFile(savedConfig))

            assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
            assertFalse(child.isAlive)
            assertFalse(Files.exists(savedConfig))
        } finally {
            releaseStarter.countDown()
            runtime.stop()
        }
    }

    private class ExitedProcess(private val exitCode: Int) : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitCode
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class ResistantThenStoppableProcess : Process() {
        private val done = CountDownLatch(1)

        @Volatile private var alive = true

        @Volatile private var exitCode = 0
        var timedWaitCalls: Int = 0
            private set
        var normalDestroyCalls: Int = 0
            private set
        var forceDestroyCalls: Int = 0
            private set
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            done.await()
            return exitValue()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            timedWaitCalls++
            return when (timedWaitCalls) {
                1 -> false // Launch grace period.
                2, 3 -> false // First stop: destroy and destroyForcibly both fail.
                else -> done.await(timeout, unit)
            }
        }
        override fun exitValue(): Int = if (alive) error("process is still running") else exitCode
        override fun pid(): Long = 77L
        override fun destroy() {
            normalDestroyCalls++
            if (normalDestroyCalls > 1) finish(0)
        }
        override fun destroyForcibly(): Process {
            forceDestroyCalls++
            if (forceDestroyCalls > 1) finish(137)
            return this
        }
        override fun isAlive(): Boolean = alive

        private fun finish(code: Int) {
            exitCode = code
            alive = false
            done.countDown()
        }
    }
}
