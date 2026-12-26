package ru.ozero.desktop.settings

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources

class DesktopProcessLaunchCancellationTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `cancelled child is awaited after repeated interrupts and caller flag is restored`() {
        val child = FakeProcess(interrupts = 3, exitsOnForceWait = true)
        try {
            stopCancelledLaunch(child) { 0L }
            assertEquals(1, child.destroyCalls)
            assertEquals(1, child.forceCalls)
            assertEquals(4, child.waitCalls)
            assertFalse(child.isAlive)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `failed forced stop retains ownership and preserves original interruption`() {
        val child = FakeProcess(interrupts = 0, exitsOnForceWait = false)
        val original = InterruptedException("launch interrupted")
        cleanupCancelledLaunch(child, original) { 0L }
        assertEquals(1, child.destroyCalls)
        assertEquals(1, child.forceCalls)
        assertEquals(2, child.waitCalls)
        val failure = original.suppressed.single() as CancelledLaunchStillRunningException
        assertSame(child, failure.process)
        assertTrue(CancelledLaunchOwnership.contains(child))
        child.finish()
        assertFalse(CancelledLaunchOwnership.contains(child))
    }

    @Test
    fun `already interrupted caller skips grace and preserves its flag`() {
        val child = FakeProcess(interrupts = 0, exitsOnForceWait = true)
        try {
            Thread.currentThread().interrupt()
            stopCancelledLaunch(child) { 0L }
            assertEquals(1, child.waitCalls)
            assertEquals(1, child.forceCalls)
            assertFalse(child.isAlive)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun `failed exit notification is retried and completed children are released`() {
        val child = FakeProcess(interrupts = 0, exitsOnForceWait = false)
        val original = InterruptedException()
        cleanupCancelledLaunch(child, original) { 0L }
        child.failNotification()
        CancelledLaunchOwnership.retry()
        assertEquals(2, child.forceCalls)
        assertTrue(CancelledLaunchOwnership.contains(child))
        child.finish()
        CancelledLaunchOwnership.retry()
        assertFalse(CancelledLaunchOwnership.contains(child))
    }

    @Test
    fun `repeated interrupts cannot extend the force deadline`() {
        val child = FakeProcess(interrupts = 100, exitsOnForceWait = false)
        val original = InterruptedException()
        var calls = 0
        try {
            cleanupCancelledLaunch(child, original) {
                if (calls++ < 2) 0L else TimeUnit.MILLISECONDS.toNanos(501)
            }
            assertEquals(2, child.waitCalls)
            assertTrue(original.suppressed.single() is CancelledLaunchStillRunningException)
            assertTrue(CancelledLaunchOwnership.contains(child))
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            child.finish()
            Thread.interrupted()
        }
    }

    @Test
    fun `failed graceful destroy still requests force and retains child`() {
        val child = FakeProcess(interrupts = 0, exitsOnForceWait = false, failDestroy = true)
        val original = InterruptedException()
        cleanupCancelledLaunch(child, original) { 0L }
        assertEquals(1, child.forceCalls)
        assertEquals(1, child.waitCalls)
        val failure = original.suppressed.single() as CancelledLaunchStillRunningException
        assertEquals("destroy failed", failure.suppressed.single().message)
        assertTrue(CancelledLaunchOwnership.contains(child))
        child.finish()
        assertFalse(CancelledLaunchOwnership.contains(child))
    }

    private class FakeProcess(
        var interrupts: Int,
        val exitsOnForceWait: Boolean,
        val failDestroy: Boolean = false,
    ) : Process() {
        var destroyCalls = 0
        var forceCalls = 0
        var waitCalls = 0
        private var alive = true
        private val exit = CompletableFuture<Process>()

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = error("Unexpected unbounded wait")

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            assertTrue(timeout > 0)
            waitCalls++
            if (interrupts > 0) {
                interrupts--
                throw InterruptedException()
            }
            if (forceCalls > 0 && exitsOnForceWait) finish()
            return !alive
        }

        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun isAlive() = alive

        override fun destroy() {
            destroyCalls++
            if (failDestroy) throw IllegalStateException("destroy failed")
        }

        override fun destroyForcibly(): Process {
            forceCalls++
            return this
        }

        override fun onExit(): CompletableFuture<Process> = exit

        fun finish() {
            alive = false
            exit.complete(this)
        }

        fun failNotification() {
            exit.completeExceptionally(IllegalStateException("notification failed"))
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `empty commands fail and non Linux systems preserve original arguments`() {
        assertThrows(IllegalArgumentException::class.java) { parentBoundCommand(emptyList()) }
        val original = System.getProperty("os.name")
        val command = listOf("program", "argument with spaces")
        try {
            System.setProperty("os.name", "Windows 11")
            assertSame(command, parentBoundCommand(command))
            assertThrows(IOException::class.java) {
                startParentBoundProcess(ProcessBuilder("invalid\u0000command"))
            }
        } finally {
            System.setProperty("os.name", original)
        }
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `interruption before queuing never creates a child and preserves interrupt status`() {
        val output = root.resolve("result")
        val builder = ProcessBuilder(parentBoundCommand(listOf("/bin/true"))).redirectOutput(output.toFile())
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) { startParentBoundProcess(builder) }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        assertFalse(Files.exists(output))
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `interruption during a launch restores the caller flag and leaves the launcher usable`() {
        assumeTrue(Files.isExecutable(Path.of("/usr/bin/setpriv")))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val redirect = object : File(root.resolve("result").toString()) {
            override fun getPath(): String {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                return super.getPath()
            }
        }
        val builder = ProcessBuilder(parentBoundCommand(listOf("/bin/cat"))).redirectOutput(redirect)
        val failure = AtomicReference<Throwable>()
        val restored = AtomicBoolean()
        val caller = Thread {
            try {
                startParentBoundProcess(builder).destroyForcibly()
            } catch (error: Throwable) {
                restored.set(Thread.currentThread().isInterrupted)
                failure.set(error)
            }
        }
        caller.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            caller.interrupt()
        } finally {
            release.countDown()
            caller.join(5000)
        }

        assertFalse(caller.isAlive)
        assertTrue(failure.get() is InterruptedException, failure.get()?.toString())
        assertTrue(restored.get())
        assertTrue(Files.exists(root.resolve("result")))
        val next = startParentBoundProcess(ProcessBuilder(parentBoundCommand(listOf("/bin/true"))))
        assertTrue(next.waitFor(5, TimeUnit.SECONDS))
        assertEquals(0, next.exitValue())
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    fun `ordinary commands and incomplete setpriv prefixes surface launch failures directly`() {
        val missing = root.resolve("missing").toFile()
        val commands = listOf(
            listOf("/bin/true"),
            listOf("/bin/true", "--pdeathsig=TERM", "--"),
            listOf("/usr/bin/setpriv", "--help", "--"),
            listOf("/usr/bin/setpriv", "--pdeathsig=TERM", "--help"),
            parentBoundCommand(listOf("/bin/true")),
        )
        for (command in commands) {
            assertThrows(IOException::class.java) {
                startParentBoundProcess(ProcessBuilder(command).directory(missing))
            }
        }
        assertFalse(missing.exists())
    }
}
