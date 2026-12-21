package ru.ozero.desktop.engines.singbox

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class DesktopSingboxProcessLateObserverFailureTest {
    @Test
    fun `failed observation after child exit releases config and permits replacement`(@TempDir temp: Path) {
        val executable = Files.writeString(temp.resolve("sing-box"), "fake")
        executable.toFile().setExecutable(true)
        val directory = Files.createDirectory(temp.resolve("private"))
        val observer = CompletableFuture<Process>()
        val first = Child(observer)
        val second = Child(CompletableFuture())
        val children = ArrayDeque(listOf(first, second))
        val runtime = DesktopSingboxProcess(executable, processStarter = { builder ->
            if ("check" in builder.command()) Child(CompletableFuture(), 0) else children.removeFirst()
        })

        runtime.use {
            assertTrue(it.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
            val signal = checkNotNull(it.exitSignal()).toCompletableFuture()
            val oldConfig = Files.list(directory).use { files -> files.findFirst().orElseThrow() }
            first.destroy()
            observer.completeExceptionally(IllegalStateException("observer failed"))
            assertTrue(signal.isCompletedExceptionally)
            assertEquals(
                DesktopSingboxProcess.State.Failed("sing-box process exit could not be observed."),
                it.state(),
            )
            assertNull(it.runningExitSignal())
            assertFalse(Files.exists(oldConfig))
            assertTrue(it.start("{}", directory) is DesktopSingboxProcess.State.ProcessRunning)
            assertTrue(second.isAlive)
        }
        assertFalse(second.isAlive)
        assertTrue(Files.list(directory).use { files -> !files.findAny().isPresent })
    }

    private class Child(private val observer: CompletableFuture<Process>, private var code: Int? = null) : Process() {
        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitValue()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !isAlive()
        override fun exitValue(): Int = code ?: throw IllegalThreadStateException()
        override fun isAlive(): Boolean = code == null
        override fun pid(): Long = 123
        override fun onExit(): CompletableFuture<Process> = observer
        override fun destroy() {
            code = 0
        }
        override fun destroyForcibly(): Process = apply { destroy() }
    }
}
