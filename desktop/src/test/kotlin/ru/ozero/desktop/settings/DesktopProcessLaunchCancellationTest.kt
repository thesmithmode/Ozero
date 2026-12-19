package ru.ozero.desktop.settings

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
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
