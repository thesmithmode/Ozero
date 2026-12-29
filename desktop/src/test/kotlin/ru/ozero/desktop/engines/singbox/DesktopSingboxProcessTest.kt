package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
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
    fun `validation launch preserves only bounded nested Windows process and pipe codes`(@TempDir directory: Path) {
        val executable = Files.writeString(directory.resolve("sing-box"), "fixture")
        executable.toFile().setExecutable(true)
        for ((native, expected) in listOf(
            "CreateProcess error=5, private path" to "win32=5",
            "CreatePipe failed, error=87" to "createpipe=87",
        )) {
            val runtime = DesktopSingboxProcess(executable, processStarter = { builder ->
                assertEquals(directory.toAbsolutePath().normalize().toFile(), builder.directory())
                throw IOException("private command", IOException(native))
            })
            repeat(2) {
                val result = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
                assertEquals("Could not launch config validation (IOException; $expected).", result.message)
                assertTrue(Files.isDirectory(directory))
            }
            runtime.close()
        }
    }

    @Test
    fun `Windows startup errors retain only a bounded code and never the command path`(@TempDir directory: Path) {
        val executable = Files.writeString(directory.resolve("sing-box"), "fixture")
        executable.toFile().setExecutable(true)
        val runtime = DesktopSingboxProcess(executable, processStarter = {
            throw IOException("Cannot run program private-token: CreateProcess error=5, Access is denied")
        })
        val result = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
        assertEquals("Could not launch config validation (IOException; win32=5).", result.message)
        assertEquals("IOException", safeProcessFailure(IOException("CreateProcess error=999999, private-token")))
        assertEquals("IOException", safeProcessFailure(IOException("private-token")))
        assertEquals(
            "IllegalStateException",
            safeProcessFailure(IllegalStateException("CreateProcess error=5, private")),
        )
        runtime.close()
    }

    @Test
    fun `validation launch IO without a Windows code reports only its stage`(@TempDir directory: Path) {
        val executable = Files.writeString(directory.resolve("sing-box"), "fixture")
        executable.toFile().setExecutable(true)
        val runtime = DesktopSingboxProcess(executable, processStarter = { throw IOException("private-token") })
        val result = runtime.start("{}", directory) as DesktopSingboxProcess.State.Failed
        assertEquals("Could not launch config validation (IOException).", result.message)
        runtime.close()
    }

    @Test
    fun `validation IO identifies output stdin and wait stages without exception text`(@TempDir directory: Path) {
        val executable = Files.writeString(directory.resolve("sing-box"), "fixture")
        executable.toFile().setExecutable(true)
        for (stage in listOf("output", "stdin-open", "stdin-write", "stdin-close", "wait")) {
            val runtime = DesktopSingboxProcess(executable, processStarter = { ValidationIoProcess(stage) })
            val result = runtime.startFromStdin("{}", directory, { true }, 1_000) as DesktopSingboxProcess.State.Failed
            assertEquals("Could not validate config ($stage; IOException).", result.message)
            runtime.close()
        }
    }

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

    @Test
    fun `rejected config never launches the runtime process and removes the private config`(
        @TempDir temporaryDirectory: Path,
    ) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        var processStarts = 0
        val runtime = DesktopSingboxProcess(
            executable = executable,
            processStarter = { builder ->
                processStarts++
                check(builder.command().contains("check"))
                ExitedProcess(19)
            },
        )

        val state = runtime.start("{}", privateDirectory, readinessProbe = { true })

        assertTrue(state is DesktopSingboxProcess.State.Failed)
        assertTrue((state as DesktopSingboxProcess.State.Failed).message.contains("config rejected (exit 19)"))
        assertEquals(1, processStarts)
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }

    @Test
    fun `config validation timeout terminates the checker and removes its private config`(
        @TempDir temporaryDirectory: Path,
    ) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val validationProcess = TimedValidationProcess()
        var processStarts = 0
        val runtime = DesktopSingboxProcess(
            executable = executable,
            startupTimeoutSeconds = 1,
            shutdownTimeoutSeconds = 1,
            processStarter = { builder ->
                processStarts++
                check(builder.command().contains("check"))
                validationProcess
            },
        )

        val state = runtime.start("{}", privateDirectory, readinessProbe = { true })

        assertTrue(state is DesktopSingboxProcess.State.Failed)
        assertTrue((state as DesktopSingboxProcess.State.Failed).message.contains("validation timed out"))
        assertEquals(1, processStarts)
        assertTrue(validationProcess.destroyed)
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }

    @Test
    fun `check receives a private config file from the selected app data directory`(@TempDir temporaryDirectory: Path) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val process = ControlledProcess()
        var configObserved = false
        val runtime = DesktopSingboxProcess(
            executable = executable,
            processStarter = { builder ->
                val configArgument = builder.command().windowed(2).first { it[0] == "-c" }[1]
                val configPath = Path.of(configArgument)
                if (builder.command().contains("check")) {
                    configObserved = true
                    assertEquals(privateDirectory.toAbsolutePath().normalize(), configPath.parent)
                    assertEquals("{\"credential\":\"private-value\"}", Files.readString(configPath))
                    runCatching { Files.getPosixFilePermissions(configPath) }.getOrNull()?.let { permissions ->
                        assertEquals(
                            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                            permissions,
                        )
                    }
                    ExitedProcess(0)
                } else {
                    process
                }
            },
        )

        val state = runtime.start(
            "{\"credential\":\"private-value\"}",
            privateDirectory,
            readinessProbe = { true },
        )

        assertTrue(configObserved)
        assertTrue(state is DesktopSingboxProcess.State.ProcessRunning)
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
    }

    @Test
    fun `runtime child exit completes the exit signal reports failure and removes its config`(
        @TempDir temporaryDirectory: Path,
    ) {
        val executable = Files.writeString(temporaryDirectory.resolve("sing-box"), "test binary")
        executable.toFile().setExecutable(true)
        val privateDirectory = Files.createDirectory(temporaryDirectory.resolve("private"))
        val process = ControlledProcess()
        val runtime = DesktopSingboxProcess(
            executable = executable,
            processStarter = { builder ->
                if (builder.command().contains("check")) ExitedProcess(0) else process
            },
        )
        val state = runtime.start("{}", privateDirectory, readinessProbe = { true })
        assertTrue(state is DesktopSingboxProcess.State.ProcessRunning)
        val exitSignal = runtime.exitSignal()?.toCompletableFuture()

        process.exitWith(23)

        assertEquals(23, exitSignal?.get(5, TimeUnit.SECONDS))
        val failed = runtime.state() as? DesktopSingboxProcess.State.Failed
        assertTrue(failed?.message?.contains("exit 23") == true)
        assertFalse(Files.list(privateDirectory).use { it.findAny().isPresent })
        assertEquals(DesktopSingboxProcess.State.Stopped, runtime.stop())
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

    private class ValidationIoProcess(private val stage: String) : Process() {
        override fun getOutputStream(): OutputStream {
            if (stage == "stdin-open") throw IOException("private path")
            return object : OutputStream() {
                override fun write(value: Int) {
                    if (stage == "stdin-write") throw IOException("private payload")
                }
                override fun close() {
                    if (stage == "stdin-close") throw IOException("private path")
                }
            }
        }
        override fun getInputStream(): InputStream {
            if (stage == "output") throw IOException("private path")
            return ByteArrayInputStream(byteArrayOf())
        }
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (stage == "wait") throw IOException("private endpoint")
            return true
        }
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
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

        @Volatile
        private var result = 0

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            finished.await()
            return exitValue()
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = finished.await(timeout, unit)

        override fun exitValue(): Int = if (alive) error("process is still running") else result
        override fun pid(): Long = 1
        override fun destroy() {
            exitWith(0)
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = alive

        fun exitWith(code: Int) {
            result = code
            alive = false
            finished.countDown()
        }
    }

    private class TimedValidationProcess : Process() {
        var destroyed = false
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = if (destroyed) 143 else error("process is still running")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = destroyed
        override fun exitValue(): Int = if (destroyed) 143 else error("process is still running")
        override fun destroy() {
            destroyed = true
        }
        override fun destroyForcibly(): Process {
            destroy()
            return this
        }
        override fun isAlive(): Boolean = !destroyed
    }
}
