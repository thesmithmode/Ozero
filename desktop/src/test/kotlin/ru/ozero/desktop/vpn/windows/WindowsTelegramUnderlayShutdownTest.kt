package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsTelegramUnderlayShutdownTest {
    @TempDir
    lateinit var temp: Path

    private val ready = "READY 12345 " + "A".repeat(43) + "\n"
    private val flow = "FLOW 42 12 192.168.10.20 50124 149.154.175.50 443\n"

    @Test
    fun `shutdown escalates only after each bounded wait and removes the private runtime`() {
        val expected = listOf("wait:5", "destroy", "wait:2", "force", "wait:2")
        for (waits in 1..3) {
            val helper = Helper(exitOnWait = waits)
            val runtime = Files.createDirectory(temp.resolve("runtime-$waits"))
            Files.writeString(runtime.resolve("ozero-tgwss-underlay.exe"), "fixture")
            val session = session(helper, runtime)
            session.initialize()
            session.close()
            session.close()
            assertEquals(expected.take(2 * waits - 1), helper.events)
            assertFalse(Files.exists(runtime))
        }
    }

    @Test
    fun `runtime deletion failure stays retryable without signalling the helper again`() {
        val helper = Helper()
        val runtime = Files.createDirectory(temp.resolve("runtime"))
        val binary = Files.createFile(runtime.resolve("ozero-tgwss-underlay.exe"))
        var deletions = 0
        val session = WindowsTelegramUnderlayRelay.Session(helper, runtime, 12, removeRuntime = {
            assertEquals(runtime, it)
            assertFalse(helper.isAlive)
            deletions++
            if (deletions <= 2) throw AccessDeniedException(binary.toString())
            Files.delete(binary)
            Files.delete(runtime)
        }) { error("unexpected permit") }
        session.initialize()
        val first = assertThrows(IOException::class.java) { session.close() }
        assertTrue(first.cause is AccessDeniedException)
        assertThrows(AccessDeniedException::class.java) { session.close() }
        assertTrue(Files.exists(binary))
        session.close()
        assertFalse(Files.exists(runtime))
        session.close()
        assertEquals(3, deletions)
        assertEquals(listOf("wait:5"), helper.events)
    }

    @Test
    fun `foreign file remains and a retired path is not visited again`() {
        val runtime = Files.createDirectory(temp.resolve("runtime"))
        val binary = Files.createFile(runtime.resolve("ozero-tgwss-underlay.exe"))
        val foreign = Files.createFile(runtime.resolve("keep"))
        val session = session(Helper(), runtime)
        session.initialize()
        val error = assertThrows(IOException::class.java) { session.close() }
        assertTrue(error.cause is DirectoryNotEmptyException)
        assertFalse(Files.exists(binary))
        assertTrue(Files.exists(foreign))
        Files.createFile(binary) // A new file at an already-retired helper path is not ours.
        Files.delete(foreign)
        assertThrows(DirectoryNotEmptyException::class.java) { session.close() }
        assertTrue(Files.exists(binary))
        Files.delete(binary)
        session.close()
        assertFalse(Files.exists(runtime))
        Files.createDirectory(runtime)
        session.close()
        assertTrue(Files.isDirectory(runtime))
    }

    @Test
    fun `helper still alive after forced termination reports timeout without requesting an exit code`() {
        val helper = Helper(exitOnWait = 4)
        val runtime = Files.createDirectory(temp.resolve("runtime"))
        val binary = Files.createFile(runtime.resolve("ozero-tgwss-underlay.exe"))
        val session = session(helper, runtime)
        session.initialize()
        val failure = assertThrows(IOException::class.java) { session.close() }
        assertEquals("Windows TGWSS underlay helper did not exit after forced termination", failure.cause?.message)
        val firstAttempt = listOf("wait:5", "destroy", "wait:2", "force", "wait:2", "force")
        assertEquals(firstAttempt, helper.events)
        assertTrue(helper.isAlive)
        assertTrue(Files.isRegularFile(binary))

        session.close()
        assertFalse(helper.isAlive)
        assertFalse(Files.exists(runtime))
        session.close()
        assertEquals(firstAttempt + "wait:5", helper.events)
    }

    @Test
    fun `nonzero exit remains visible when command stream close also fails`() {
        val helper = Helper(exitCode = 17, failStreamClose = true)
        val session = session(helper)
        session.initialize()
        val failure = assertThrows(IOException::class.java) { session.close() }
        assertEquals("stdin failure", failure.cause?.message)
        assertEquals(
            "Windows TGWSS underlay helper exited with status 17",
            failure.cause?.suppressed?.single()?.message,
        )
        assertEquals(listOf("force"), helper.events)
        assertFalse(Files.exists(temp.resolve("runtime")))
    }

    @Test
    fun `nonzero exit alone fails shutdown and repeat close does not signal a dead process`() {
        val helper = Helper(exitCode = 23)
        val session = session(helper)
        session.initialize()
        val failure = assertThrows(IOException::class.java) { session.close() }
        assertEquals("Windows TGWSS underlay helper exited with status 23", failure.cause?.message)
        session.close()
        assertEquals(listOf("wait:5"), helper.events)
    }

    @Test
    fun `failed readiness and exit immediately after readiness never expose a usable session`() {
        val empty = Helper(data = "")
        val missing = session(empty)
        val failure = assertThrows(ExecutionException::class.java) { missing.initialize() }
        assertEquals("Windows TGWSS helper closed before readiness", failure.cause?.message)
        missing.close()
        val dead = Helper(exitOnWait = 0)
        val exited = session(dead)
        val exitedFailure = assertThrows(IllegalStateException::class.java) { exited.initialize() }
        assertEquals("Windows TGWSS helper exited after readiness", exitedFailure.message)
        exited.close()
    }

    @Test
    fun `shutdown retries pending permits and preserves reader failure and process status`() {
        val helper = Helper(data = ready + flow, exitCode = 13)
        val attempts = AtomicInteger()
        val firstRelease = CountDownLatch(1)
        val session = WindowsTelegramUnderlayRelay.Session(
            helper, Files.createDirectory(temp.resolve("runtime")), 12,
        ) {
            AutoCloseable {
                val count = attempts.incrementAndGet()
                firstRelease.countDown()
                if (count < 3) throw IOException("release $count")
            }
        }
        session.initialize()
        assertTrue(firstRelease.await(2, TimeUnit.SECONDS))
        val failure = assertThrows(IOException::class.java) { session.close() }
        assertEquals("release 2", failure.cause?.cause?.message)
        assertEquals("release 1", failure.cause?.suppressed?.first()?.cause?.message)
        assertEquals("Windows TGWSS underlay helper exited with status 13", failure.cause?.suppressed?.last()?.message)
        assertEquals(2, attempts.get())
        val retried = assertThrows(IOException::class.java) { session.close() }
        assertEquals("release 1", retried.cause?.cause?.message)
        assertEquals(3, attempts.get())
        session.close()
        assertEquals(3, attempts.get())
    }

    private fun session(helper: Helper, runtime: Path = Files.createDirectory(temp.resolve("runtime"))) =
        WindowsTelegramUnderlayRelay.Session(helper, runtime, 12) { error("unexpected flow") }

    private inner class Helper(
        data: String = ready,
        private val exitOnWait: Int = 1,
        private val exitCode: Int = 0,
        private val failStreamClose: Boolean = false,
    ) : Process() {
        private val input = data.byteInputStream()
        private val output = object : ByteArrayOutputStream() {
            override fun close() {
                if (failStreamClose) throw IOException("stdin failure")
                super.close()
            }
        }
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        private val waits = AtomicInteger()
        override fun getInputStream() = input
        override fun getOutputStream(): ByteArrayOutputStream = output
        override fun getErrorStream() = "fixture".byteInputStream()
        override fun waitFor(): Int = error("unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            events += "wait:${unit.toSeconds(timeout)}"
            return waits.incrementAndGet() >= exitOnWait
        }
        override fun isAlive() = waits.get() < exitOnWait
        override fun exitValue(): Int {
            check(!isAlive)
            return exitCode
        }
        override fun destroy() {
            events += "destroy"
        }
        override fun destroyForcibly(): Process {
            events += "force"
            if (failStreamClose) waits.set(exitOnWait)
            return this
        }
    }
}
