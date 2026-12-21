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
    fun `interrupted shutdown still attempts forced cleanup and preserves interruption`() {
        val child = object : ResistantThenStoppableProcess() {
            var interruptWait = false

            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                if (interruptWait) {
                    interruptWait = false
                    throw InterruptedException()
                }
                return super.waitFor(timeout, unit)
            }
        }
        val runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        val directory = temp.resolve("private-interrupted-stop")
        assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
        child.interruptWait = true
        var interrupted = false
        val result = try {
            runtime.stop()
        } finally {
            interrupted = Thread.interrupted()
        }
        assertTrue(interrupted)
        assertTrue(result is DesktopSingboxProcess.State.Failed)
        assertEquals(1, child.forceDestroyCalls)
        assertTrue(Files.list(directory).use { it.findAny().isPresent })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertTrue(Files.list(directory).use { it.findAny().isEmpty })
    }

    @Test
    fun `concurrent stop cannot report success while child cleanup is pending`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val child = object : ResistantThenStoppableProcess() {
            override fun destroy() {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                super.destroy()
                super.destroy()
            }
        }
        val runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        val directory = temp.resolve("private-concurrent-stop")
        assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
        val stopping = CompletableFuture.supplyAsync { runtime.stop() }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(runtime.state() is DesktopSingboxProcess.State.Failed)
            assertTrue(runtime.stop() is DesktopSingboxProcess.State.Failed)
            assertTrue(runtime.start("replacement", directory) is DesktopSingboxProcess.State.Failed)
            assertTrue(Files.list(directory).use { it.findAny().isPresent })
        } finally {
            release.countDown()
        }
        assertEquals(DesktopSingboxProcess.State.Stopped, stopping.get(5, TimeUnit.SECONDS))
        assertFalse(child.isAlive)
        assertTrue(Files.list(directory).use { it.findAny().isEmpty })
    }

    @Test
    fun `interrupted readiness preserves interruption and keeps a resistant child for retry`() {
        val child = object : ResistantThenStoppableProcess() {
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                if (isAlive) throw InterruptedException()
                return true
            }
        }
        val runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        val directory = temp.resolve("private-interrupted-start")
        var interrupted = false
        val result = try {
            runtime.start("{}", directory)
        } finally {
            interrupted = Thread.interrupted()
        }
        assertTrue(interrupted)
        assertTrue(result is DesktopSingboxProcess.State.Failed)
        assertEquals(1, child.forceDestroyCalls)
        assertTrue(Files.list(directory).use { it.findAny().isPresent })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertTrue(Files.list(directory).use { it.findAny().isEmpty })
    }

    @Test
    fun `interrupted process creation releases config and preserves interruption`() {
        for (interruptChecker in listOf(true, false)) {
            val runtime = runtime { builder ->
                if (interruptChecker || "check" !in builder.command()) throw InterruptedException()
                ExitedProcess(0)
            }
            val directory = temp.resolve("private-launch-$interruptChecker")
            var interrupted = false
            val result = try {
                runtime.start("{}", directory)
            } finally {
                interrupted = Thread.interrupted()
            }
            assertTrue(interrupted)
            assertTrue(result is DesktopSingboxProcess.State.Failed)
            assertTrue(Files.list(directory).use { it.findAny().isEmpty })
            assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        }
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

    @Test
    fun `cancelled validation keeps its config until the late checker can be terminated`() {
        val checker = ResistantThenStoppableProcess()
        lateinit var runtime: DesktopSingboxProcess
        runtime = runtime {
            runtime.stop()
            checker
        }
        assertRetryable(runtime, checker)
    }

    @Test
    fun `a validation timeout retains a resistant checker until a successful stop`() {
        val checker = ResistantThenStoppableProcess()
        val runtime = runtime { checker }
        assertRetryable(runtime, checker)
        assertEquals(1, checker.forceDestroyCalls)
    }

    @Test
    fun `capture failure retains a resistant checker or runtime without publishing a session`() {
        for (failChecker in listOf(true, false)) {
            val child = object : ResistantThenStoppableProcess() {
                override fun getInputStream(): InputStream = throw java.io.IOException("sensitive pipe detail")
            }
            val runtime = runtime { builder ->
                if (!failChecker && "check" in builder.command()) ExitedProcess(0) else child
            }
            assertRetryable(runtime, child)
        }
    }

    @Test
    fun `losing the exit observer of a live child does not release its config or permit replacement`() {
        val observer = CompletableFuture<Process>()
        val child = object : ResistantThenStoppableProcess() {
            override fun onExit() = observer
        }
        val runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        val directory = temp.resolve("private")
        assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
        val signal = checkNotNull(runtime.exitSignal()).toCompletableFuture()
        observer.completeExceptionally(IllegalStateException("observer failed"))
        assertTrue(signal.isCompletedExceptionally)
        assertTrue(runtime.state() is DesktopSingboxProcess.State.Failed)
        assertTrue(runtime.start("replacement", directory) is DesktopSingboxProcess.State.Failed)
        assertTrue(runtime.stop() is DesktopSingboxProcess.State.Failed)
        assertTrue(child.isAlive)
        assertEquals(1L, Files.list(directory).use { it.count() })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertFalse(child.isAlive)
        assertTrue(Files.list(directory).use { it.findAny().isEmpty })
    }

    @Test
    fun `a process without an exit observer is never published and cleanup stays retryable`() {
        val child = object : ResistantThenStoppableProcess() {
            override fun onExit(): CompletableFuture<Process> = throw UnsupportedOperationException("sensitive")
        }
        val runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        assertRetryable(runtime, child)
    }

    @Test
    fun `cancellation during exit observer registration cannot publish a stale running state`() {
        lateinit var runtime: DesktopSingboxProcess
        val child = object : ResistantThenStoppableProcess() {
            override fun onExit(): CompletableFuture<Process> {
                runtime.stop()
                return CompletableFuture()
            }
        }
        runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        val directory = temp.resolve("private")
        assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.Failed)
        assertFalse(child.isAlive)
        assertTrue(Files.list(directory).use { it.findAny().isEmpty })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
    }

    @Test
    fun `late exit after failed forced termination removes the retained configuration`() {
        val observer = CompletableFuture<Process>()
        val child = object : ResistantThenStoppableProcess() {
            override fun onExit() = observer
        }
        val runtime = runtime { builder -> if ("check" in builder.command()) ExitedProcess(0) else child }
        val directory = temp.resolve("private")
        assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
        assertTrue(runtime.stop() is DesktopSingboxProcess.State.Failed)
        assertEquals(1L, Files.list(directory).use { it.count() })
        child.destroy()
        observer.complete(child)
        assertTrue(Files.list(directory).use { it.findAny().isEmpty })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertEquals(2, child.normalDestroyCalls)
    }

    private fun runtime(starter: (ProcessBuilder) -> Process): DesktopSingboxProcess {
        val executable = Files.writeString(temp.resolve("sing-box"), "fixture")
        executable.toFile().setExecutable(true)
        return DesktopSingboxProcess(executable, shutdownTimeoutSeconds = 1, processStarter = starter)
    }

    private fun assertRetryable(runtime: DesktopSingboxProcess, child: Process) {
        val directory = Files.createTempDirectory(temp, "private")
        val failure = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
        assertFalse(failure.message.contains("sensitive"))
        assertTrue(child.isAlive)
        assertEquals(failure, runtime.start("replacement", directory))
        val config = Files.list(directory).use { it.findFirst().orElseThrow() }
        assertEquals("{}", Files.readString(config))
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertFalse(child.isAlive)
        assertFalse(Files.exists(config))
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

    private open class ResistantThenStoppableProcess : Process() {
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
