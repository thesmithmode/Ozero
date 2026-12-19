package ru.ozero.desktop.settings

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir

@EnabledOnOs(OS.LINUX)
class DesktopLinuxProcessQueueTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `cancelled queued redirect never opens while an interrupted start still waits for cleanup`() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setpriv")))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val firstOutput = root.resolve("started")
        val secondOutput = root.resolve("cancelled")
        val blocked = object : File(firstOutput.toString()) {
            override fun getPath(): String {
                entered.countDown()
                check(release.await(15, TimeUnit.SECONDS))
                return super.getPath()
            }
        }
        val starting = LaunchCaller(blocked)
        val queued = LaunchCaller(secondOutput.toFile())
        starting.thread.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            queued.thread.start()
            queued.awaitWaiting("await")
            queued.thread.interrupt()
            queued.assertCancelled()
            starting.thread.interrupt()
            starting.awaitWaiting("cancelOrWaitForStart")
            starting.thread.interrupt()
        } finally {
            release.countDown()
            starting.thread.join(5000)
            queued.thread.join(5000)
        }
        starting.assertCancelled()
        val next = startParentBoundProcess(ProcessBuilder(parentBoundCommand(listOf("/bin/true"))))
        assertTrue(next.waitFor(5, TimeUnit.SECONDS))
        assertEquals(0, next.exitValue())
        assertTrue(Files.exists(firstOutput))
        assertFalse(Files.exists(secondOutput))
    }

    @Test
    fun `cleanup escalates when a real child ignores TERM and accepts a repeated stop`() {
        withStubbornChild { process ->
            stopCancelledLaunch(process)
            assertFalse(process.isAlive)
            assertEquals(137, process.exitValue())
            stopCancelledLaunch(process)
            assertEquals(137, process.exitValue())
        }
    }

    @Test
    fun `interruption during cleanup kills the child and restores the caller interrupt`() {
        withStubbornChild { process ->
            try {
                Thread.currentThread().interrupt()
                stopCancelledLaunch(process)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(137, process.exitValue())
        }
    }

    private fun withStubbornChild(checkChild: (Process) -> Unit) {
        val process = ProcessBuilder("/bin/sh", "-c", "trap '' TERM; echo ready; exec /bin/sleep 30").start()
        try {
            val reader = process.inputReader()
            assertEquals("ready", reader.readLine())
            checkChild(process)
        } finally {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }

    private class LaunchCaller(redirect: File) {
        private val failure = AtomicReference<Throwable>()
        private val restored = AtomicBoolean()
        val thread = Thread {
            try {
                val command = ProcessBuilder(parentBoundCommand(listOf("/bin/cat"))).redirectOutput(redirect)
                startParentBoundProcess(command).destroyForcibly()
            } catch (error: Throwable) {
                restored.set(Thread.currentThread().isInterrupted)
                failure.set(error)
            }
        }

        fun awaitWaiting(method: String) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                if (thread.state == Thread.State.WAITING &&
                    thread.stackTrace.any { it.methodName == method && it.className.endsWith("LaunchRequest") }
                ) {
                    return
                }
                Thread.sleep(1)
            }
            error("Caller did not reach $method")
        }

        fun assertCancelled() {
            thread.join(5000)
            assertFalse(thread.isAlive)
            assertTrue(failure.get() is InterruptedException, failure.get()?.toString())
            assertTrue(restored.get())
        }
    }
}
