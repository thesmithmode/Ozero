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
}
