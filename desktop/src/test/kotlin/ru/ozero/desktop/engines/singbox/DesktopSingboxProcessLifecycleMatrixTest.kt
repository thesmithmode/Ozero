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
