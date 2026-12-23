package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.nonExecutableRegularFile

class DesktopSingboxProcessLifecycleMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `bundled policy process forwards probe readiness and child exit state`() {
        val observer = CompletableFuture<Process>()
        val child = Running(observer)
        val directory = Files.createDirectory(temp.resolve("policy"))
        val process = BundledPolicyTunProcess(
            DesktopSingboxProcess(executable(), processStarter = { builder ->
                if (builder.command().contains("check")) Exited(0) else child
            }),
        )
        assertEquals(PolicyTunProcess.State.Stopped, process.state())
        assertNull(process.exitSignal())
        val invalid = process.start("", directory) as PolicyTunProcess.State.Failed
        assertTrue(invalid.failure.contains("configuration is empty"))
        assertEquals(invalid, process.state())

        var probes = 0
        val started = process.start("{}", directory, { ++probes == 1 }, 1000)
        assertEquals(PolicyTunProcess.State.Running(77), started)
        assertEquals(1, probes)
        assertEquals(started, process.state())
        val signal = checkNotNull(process.exitSignal()).toCompletableFuture()
        child.destroyForcibly()
        observer.complete(child)

        assertEquals(137, signal.get(5, TimeUnit.SECONDS))
        assertTrue((process.state() as PolicyTunProcess.State.Failed).failure.contains("exit 137"))
        assertEquals(PolicyTunProcess.State.Stopped, process.stop())
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `availability covers unsupported missing non executable and supported files`() {
        val previous = System.getProperty("os.name")
        val executable = temp.resolve("sing-box")
        val dataFile = nonExecutableRegularFile()
        try {
            System.setProperty("os.name", "Plan9")
            assertFalse(DesktopSingboxProcess(executable).availability().supportedOs)

            System.setProperty("os.name", "Linux")
            val missing = DesktopSingboxProcess(executable).availability()
            assertTrue(missing.supportedOs)
            assertFalse(missing.executablePresent)
            assertFalse(missing.canStart)

            val nonExecutable = DesktopSingboxProcess(dataFile).availability()
            assertFalse(nonExecutable.executablePresent)
            assertFalse(nonExecutable.canStart)
            assertTrue(nonExecutable.reason.orEmpty().contains("not executable"))

            Files.writeString(executable, "binary")
            executable.toFile().setExecutable(true)
            assertTrue(Files.isExecutable(executable))
            val available = DesktopSingboxProcess(executable).availability()
            assertTrue(available.canStart)
            assertNull(available.reason)

            System.setProperty("os.name", "Windows 11")
            assertTrue(DesktopSingboxProcess(dataFile).availability().canStart)
            assertTrue(DesktopSingboxProcess(executable).availability().canStart)
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `blank config and private directory failures do not launch child processes`() {
        val executable = executable()
        val privateDirectory = Files.createDirectory(temp.resolve("private"))
        val launches = AtomicInteger()
        val runtime = DesktopSingboxProcess(executable, processStarter = {
            launches.incrementAndGet()
            Exited(0)
        })

        val blank = runtime.start("  ", privateDirectory)
        assertTrue(blank is DesktopSingboxProcess.State.Failed)
        assertTrue((blank as DesktopSingboxProcess.State.Failed).message.contains("configuration is empty"))
        assertEquals(0, launches.get())
        assertTrue(Files.list(privateDirectory).use { !it.findAny().isPresent })

        val directoryBlocker = Files.writeString(temp.resolve("not-a-directory"), "file")
        val failedDirectory = DesktopSingboxProcess(
            executable,
            processStarter = {
                launches.incrementAndGet()
                Exited(0)
            },
        )
            .start("{}", directoryBlocker.resolve("child"))
        assertTrue(failedDirectory is DesktopSingboxProcess.State.Failed)
        assertEquals(0, launches.get())
    }

    @Test
    fun `checker and runtime launch exceptions delete private config and retain safe class diagnostic`() {
        val executable = executable()
        val privateDirectory = Files.createDirectory(temp.resolve("private"))
        val checkerFailure = DesktopSingboxProcess(
            executable,
            processStarter = { throw IllegalStateException("private secret in process details") },
        ).start("{}", privateDirectory)
        assertTrue(checkerFailure is DesktopSingboxProcess.State.Failed)
        assertTrue((checkerFailure as DesktopSingboxProcess.State.Failed).message.contains("IllegalStateException"))
        assertFalse(checkerFailure.message.contains("private secret"))
        assertTrue(Files.list(privateDirectory).use { !it.findAny().isPresent })

        val launchFailure = DesktopSingboxProcess(
            executable,
            processStarter = { builder ->
                if (builder.command().contains("check")) Exited(0) else error("launch denied")
            },
        ).start("{}", privateDirectory, readinessProbe = { true })
        assertTrue(launchFailure is DesktopSingboxProcess.State.Failed)
        assertTrue((launchFailure as DesktopSingboxProcess.State.Failed).message.contains("IllegalStateException"))
        assertTrue(Files.list(privateDirectory).use { !it.findAny().isPresent })
    }

    @Test
    fun `failed validation and launch can be retried without retaining private configs`() {
        val directory = Files.createDirectory(temp.resolve("retry-private"))
        val child = Running()
        val commands = mutableListOf<String>()
        var checks = 0
        var launches = 0
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            val command = builder.command().single { it == "check" || it == "run" }
            commands += command
            if (command == "check") {
                Exited(if (++checks == 1) 19 else 0)
            } else {
                if (++launches == 1) throw IllegalStateException("private launch details")
                child
            }
        })
        runtime.use {
            val rejected = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
            assertTrue(rejected.message.contains("config rejected (exit 19)"))
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
            val launchFailure = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
            assertTrue(launchFailure.message.contains("IllegalStateException"))
            assertFalse(launchFailure.message.contains("private launch details"))
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
            val started = runtime.start("{}", directory, readinessProbe = { true })
            assertTrue(started is DesktopSingboxProcess.State.ProcessRunning)
            assertEquals(listOf("check", "check", "run", "check", "run"), commands)
            assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
            assertFalse(child.isAlive)
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
        }
    }

    @Test
    fun `invalid readiness timeout and throwing readiness probe terminate launched process`() {
        val executable = executable()
        val privateDirectory = Files.createDirectory(temp.resolve("private"))
        val children = mutableListOf<Running>()
        fun runtime() = DesktopSingboxProcess(executable, shutdownTimeoutSeconds = 1, processStarter = { builder ->
            if (builder.command().contains("check")) Exited(0) else Running().also(children::add)
        })

        val timeout = runtime().start("{}", privateDirectory, readinessProbe = { true }, readinessTimeoutMillis = 0)
        assertTrue(timeout is DesktopSingboxProcess.State.Failed)
        assertFalse(children.last().isAlive)
        assertTrue(Files.list(privateDirectory).use { !it.findAny().isPresent })

        val probeFailure = runtime().start("{}", privateDirectory, readinessProbe = { error("probe failure") })
        assertTrue(probeFailure is DesktopSingboxProcess.State.Failed)
        assertFalse(children.last().isAlive)
        assertTrue(Files.list(privateDirectory).use { !it.findAny().isPresent })
    }

    @Test
    fun `active start is idempotently rejected and stop cancels signal and removes config`() {
        val executable = executable()
        val privateDirectory = Files.createDirectory(temp.resolve("private"))
        val child = Running()
        val launches = AtomicInteger()
        val runtime = DesktopSingboxProcess(executable, processStarter = { builder ->
            launches.incrementAndGet()
            if (builder.command().contains("check")) Exited(0) else child
        })

        val started = runtime.start("{}", privateDirectory, readinessProbe = { true })
        assertTrue(started is DesktopSingboxProcess.State.ProcessRunning)
        val exitSignal = runtime.exitSignal()!!.toCompletableFuture()
        assertEquals(started, runtime.start("{}", privateDirectory, readinessProbe = { true }))
        assertEquals(2, launches.get())

        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertFalse(child.isAlive)
        assertTrue(exitSignal.isCompletedExceptionally)
        assertTrue(Files.list(privateDirectory).use { !it.findAny().isPresent })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
    }

    @Test
    fun `checker returned after stop is terminated without launching the runtime`() {
        val child = Running()
        val directory = Files.createDirectory(temp.resolve("private"))
        lateinit var runtime: DesktopSingboxProcess
        val commands = mutableListOf<String>()
        runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            commands += builder.command().single { it == "check" || it == "run" }
            runtime.stop()
            child
        })

        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.start("{}", directory))
        assertEquals(listOf("check"), commands)
        assertFalse(child.isAlive)
        assertNull(runtime.runningExitSignal())
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `losing the exit observer fails the signal and removes the private configuration`() {
        val observer = CompletableFuture<Process>()
        val child = Running(observer)
        val directory = Files.createDirectory(temp.resolve("private"))
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            if (builder.command().contains("check")) Exited(0) else child
        })
        runtime.use {
            val result = runtime.start("{}", directory, readinessProbe = { true })
            assertTrue(result is DesktopSingboxProcess.State.ProcessRunning)
            val signal = checkNotNull(runtime.runningExitSignal()).toCompletableFuture()
            child.destroy()
            assertNull(runtime.runningExitSignal())
            assertFalse(signal.isDone)
            val failure = IllegalStateException("observer failed")
            observer.completeExceptionally(failure)

            assertEquals(failure, assertThrows(CompletionException::class.java) { signal.join() }.cause)
            val failed = runtime.state() as DesktopSingboxProcess.State.Failed
            assertTrue(failed.message.contains("exit could not be observed"))
            assertNull(runtime.exitSignal())
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
        }
    }

    @Test
    fun `missing executable rejects start before creating private files`() {
        val runtime = DesktopSingboxProcess(temp.resolve("missing"), processStarter = { error("Unexpected process") })
        val directory = temp.resolve("private")
        val failure = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
        assertEquals(runtime.availability().reason, failure.message)
        assertNull(runtime.runningExitSignal())
        assertFalse(Files.exists(directory))
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
    }

    @Test
    fun `interrupting validation or readiness retires the child and removes its config`() {
        for (interruptChecker in listOf(true, false)) {
            val child = Running()
            val directory = Files.createTempDirectory(temp, "private")
            val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
                when {
                    interruptChecker -> child.also { Thread.currentThread().interrupt() }
                    builder.command().contains("check") -> Exited(0)
                    else -> child
                }
            })
            try {
                val result = runtime.start("{}", directory, readinessProbe = {
                    Thread.currentThread().interrupt()
                    false
                })
                val failure = result as DesktopSingboxProcess.State.Failed
                assertTrue(failure.message.contains("InterruptedException"))
                assertFalse(child.isAlive)
                assertNull(runtime.runningExitSignal())
            } finally {
                Thread.interrupted()
                runtime.close()
            }
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
        }
    }

    @Test
    fun `interruption during a successful probe prevents publication`() {
        val child = Running()
        val directory = Files.createDirectory(temp.resolve("interrupted-probe"))
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            if ("check" in builder.command()) Exited(0) else child
        })
        try {
            val result = runtime.start("{}", directory, readinessProbe = {
                Thread.currentThread().interrupt()
                true
            })
            assertTrue((result as DesktopSingboxProcess.State.Failed).message.contains("InterruptedException"))
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(child.isAlive)
            assertNull(runtime.runningExitSignal())
        } finally {
            Thread.interrupted()
            runtime.close()
        }
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `exiting during a successful readiness probe prevents publication`() {
        val child = Running()
        val directory = Files.createDirectory(temp.resolve("private"))
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            if (builder.command().contains("check")) Exited(0) else child
        })
        val start = runtime.start("{}", directory, readinessProbe = {
            child.destroyForcibly()
            true
        })

        val failure = start as DesktopSingboxProcess.State.Failed
        assertTrue(failure.message.contains("exit 137"))
        assertNull(runtime.runningExitSignal())
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `a child which exits before its observer callback can be replaced without affecting the new session`() {
        val observer = CompletableFuture<Process>()
        val first = Running(observer)
        val second = Running()
        val queue = ArrayDeque(listOf(first, second))
        val directory = Files.createDirectory(temp.resolve("private"))
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            if (builder.command().contains("check")) Exited(0) else queue.removeFirst()
        })

        runtime.use {
            assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
            val oldSignal = checkNotNull(runtime.runningExitSignal()).toCompletableFuture()
            val oldConfig = Files.list(directory).use { it.findFirst().orElseThrow() }
            first.destroy()
            assertNull(runtime.runningExitSignal())
            assertFalse(oldSignal.isDone)

            val replacement = runtime.start("{}", directory)
            assertTrue(replacement is DesktopSingboxProcess.State.ProcessRunning)
            assertTrue(oldSignal.isCompletedExceptionally)
            assertFalse(Files.exists(oldConfig))
            observer.complete(first)
            assertEquals(replacement, runtime.state())
            assertTrue(second.isAlive)
            assertFalse(checkNotNull(runtime.runningExitSignal()).toCompletableFuture().isDone)
            assertEquals(1L, Files.list(directory).use { it.count() })
        }
        assertFalse(second.isAlive)
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `unencodable config is removed without submitting a partial file to the checker`() {
        val directory = Files.createDirectory(temp.resolve("private"))
        val runtime = DesktopSingboxProcess(executable(), processStarter = { error("Unexpected launch") })
        val result = runtime.start(String(charArrayOf(0xD800.toChar())), directory)
        val failure = result as DesktopSingboxProcess.State.Failed
        assertTrue(failure.message.contains("Could not create config"))
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `reentrant start during validation cannot replace the original configuration`() {
        val directory = Files.createDirectory(temp.resolve("private"))
        lateinit var runtime: DesktopSingboxProcess
        val observedConfigs = mutableListOf<String>()
        val child = Running()
        runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            val config = Path.of(builder.command().last())
            observedConfigs += Files.readString(config)
            if (builder.command().contains("check")) {
                assertEquals(DesktopSingboxProcess.State.Stopped, runtime.start("other", directory))
                Exited(0)
            } else {
                child
            }
        })
        runtime.use {
            assertTrue(runtime.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
            assertEquals(listOf("{}", "{}"), observedConfigs)
            assertTrue(child.isAlive)
        }
        assertFalse(child.isAlive)
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `stop inside readiness callback takes precedence over a successful probe`() {
        val child = Running()
        val directory = Files.createDirectory(temp.resolve("probe-cancel"))
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            if ("check" in builder.command()) Exited(0) else child
        })
        val result = runtime.start("{}", directory, readinessProbe = {
            assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
            true
        })
        assertEquals(DesktopSingboxProcess.State.Stopped, result)
        assertFalse(child.isAlive)
        assertNull(runtime.runningExitSignal())
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `availability requires a supported platform installed executable and no rejection`() {
        for (supported in listOf(false, true)) {
            for (installed in listOf(false, true)) {
                val status = DesktopSingboxProcess.Availability(supported, installed, null)
                assertEquals(supported && installed, status.canStart)
                assertFalse(status.copy(reason = "rejected").canStart)
            }
        }
    }

    @Test
    fun `stop from exit observer cannot restart the runtime during shutdown`() {
        val directory = Files.createDirectory(temp.resolve("shutdown"))
        val child = Running()
        val launches = AtomicInteger()
        val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            launches.incrementAndGet()
            if ("check" in builder.command()) Exited(0) else child
        })
        runtime.use {
            assertTrue(it.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
            val observed = checkNotNull(it.exitSignal()).handle { _, _ ->
                listOf(runtime.stop(), runtime.start("replacement", directory))
            }
            assertEquals(DesktopSingboxProcess.State.Stopped, it.stop())
            assertEquals(List(2) { DesktopSingboxProcess.State.Stopped }, observed.toCompletableFuture().join())
            assertEquals(2, launches.get())
            assertFalse(child.isAlive)
            assertTrue(Files.list(directory).use { files -> !files.findAny().isPresent })
        }
    }

    @Test
    fun `a runtime returned after cancellation is terminated and its config removed`() {
        val child = Running()
        val directory = Files.createDirectory(temp.resolve("cancel-launch"))
        lateinit var runtime: DesktopSingboxProcess
        var launches = 0
        var replacement: DesktopSingboxProcess.State? = null
        runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
            if ("check" in builder.command()) {
                Exited(0)
            } else {
                launches++
                check(launches == 1) { "Replacement started before cancelled launch was cleaned up" }
                runtime.stop()
                replacement = runtime.start("replacement", directory)
                child
            }
        })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.start("{}", directory))
        assertEquals(DesktopSingboxProcess.State.Stopped, replacement)
        assertEquals(1, launches)
        assertFalse(child.isAlive)
        assertNull(runtime.runningExitSignal())
        assertTrue(Files.list(directory).use { !it.findAny().isPresent })
    }

    @Test
    fun `an unsuccessful probe stops polling when child exits or startup is cancelled`() {
        for (cancel in listOf(false, true)) {
            val child = Running()
            val directory = Files.createTempDirectory(temp, "probe")
            val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
                if ("check" in builder.command()) Exited(0) else child
            })
            var calls = 0
            val result = runtime.start("{}", directory, readinessProbe = {
                calls++
                if (cancel) runtime.stop() else child.destroyForcibly()
                false
            })
            if (cancel) {
                assertEquals(DesktopSingboxProcess.State.Stopped, result)
            } else {
                assertTrue((result as DesktopSingboxProcess.State.Failed).message.contains("exit 137"))
            }
            assertEquals(1, calls)
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
        }
    }

    @Test
    fun `nonpositive readiness timeout terminates the child and removes its private configuration`() {
        for (timeout in listOf(0L, -1L)) {
            val child = Running()
            val directory = Files.createTempDirectory(temp, "invalid-timeout")
            val runtime = DesktopSingboxProcess(executable(), processStarter = { builder ->
                if ("check" in builder.command()) Exited(0) else child
            })
            val result = runtime.start("{}", directory, readinessProbe = { true }, readinessTimeoutMillis = timeout)
            assertTrue((result as DesktopSingboxProcess.State.Failed).message.contains("IllegalArgumentException"))
            assertFalse(child.isAlive)
            assertNull(runtime.runningExitSignal())
            assertTrue(Files.list(directory).use { !it.findAny().isPresent })
            runtime.close()
        }
    }

    private fun executable(): Path = Files.writeString(temp.resolve("sing-box-${System.nanoTime()}"), "binary")
        .also { it.toFile().setExecutable(true) }

    private class Exited(private val exit: Int) : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exit
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = exit
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class Running(private val observer: CompletableFuture<Process>? = null) : Process() {
        override fun onExit(): CompletableFuture<Process> = observer ?: super.onExit()

        private val done = CountDownLatch(1)

        @Volatile private var alive = true

        @Volatile private var code = 0

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            done.await()
            return exitValue()
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = done.await(timeout, unit)
        override fun exitValue(): Int = if (alive) error("process is still running") else code
        override fun pid(): Long = 77L
        override fun destroy() = finish(0)
        override fun destroyForcibly(): Process = apply { finish(137) }
        override fun isAlive(): Boolean = alive

        private fun finish(exitCode: Int) {
            code = exitCode
            alive = false
            done.countDown()
        }
    }
}
