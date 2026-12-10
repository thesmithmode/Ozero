package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxProcessUnprobedReadinessTest {
    @TempDir
    lateinit var temporaryDirectory: Path

    @Test
    fun `process is accepted without a probe only when it survives the launch grace period`() {
        val (runtime, privateDirectory) = runtime { ControlledProcess() }

        val state = runtime.start("{}", privateDirectory)

        assertTrue(state is DesktopSingboxProcess.State.ProcessRunning)
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }

    @Test
    fun `process exit during unprobed grace period is rejected and config is removed`() {
        val (runtime, privateDirectory) = runtime { ExitedProcess(17) }

        val state = runtime.start("{}", privateDirectory)

        assertEquals(
            DesktopSingboxProcess.State.Failed("sing-box exited during startup (exit 17)."),
            state,
        )
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
    }

    private fun runtime(runtimeProcess: () -> Process): Pair<DesktopSingboxProcess, Path> {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val process = DesktopSingboxProcess(
            executable = executable,
            startupTimeoutSeconds = 1,
            shutdownTimeoutSeconds = 1,
            processStarter = { builder ->
                if (builder.command().contains("check")) ExitedProcess(0) else runtimeProcess()
            },
        )
        return process to privateDirectory
    }

    private class ControlledProcess : Process() {
        private val finished = CountDownLatch(1)

        @Volatile private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            finished.await()
            return exitValue()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished.await(timeout, unit)
        override fun exitValue(): Int = if (alive) error("process is still running") else 0
        override fun pid(): Long = 42L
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
}
