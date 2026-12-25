package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BoundedProcessOutputTest {
    @Test
    fun `output read failure remains the cause even after a successful process exit`() {
        val readFailure = IOException("pipe read failed")
        val process = object : CompletedProcess(byteArrayOf(), exitCode = 0) {
            override fun getInputStream(): InputStream = object : InputStream() {
                override fun read(): Int = throw readFailure
            }
        }

        val failure = assertThrows(IOException::class.java) {
            BoundedProcessOutput.run({ process }, 100, 8)
        }
        assertEquals("Could not read Windows system command output.", failure.message)
        assertSame(readFailure, failure.cause)
    }

    @Test
    fun `bounded termination reports an unconfirmed exit and retries cleanup before returning`() {
        for (interrupt in listOf(false, true)) {
            var attempts = 0
            var now = 0L
            val process = object : CompletedProcess(byteArrayOf(), exitCode = 1) {
                override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                    check(attempts == 0)
                    if (interrupt) throw InterruptedException()
                    return false
                }
                override fun destroyForcibly(): Process = apply { attempts++ }
                override fun isAlive() = attempts < 2
            }
            try {
                val failure = assertThrows(IOException::class.java) {
                    BoundedProcessOutput.run({ process }, 100, 1) {
                        now.also { now += TimeUnit.SECONDS.toNanos(3) }
                    }
                }
                val cause = if (interrupt) requireNotNull(failure.cause) else failure
                val prefix = if (interrupt) "Interrupted" else "Timed-out"
                assertEquals("$prefix Windows command is still running.", cause.suppressed.single().message)
                assertEquals(2, attempts)
                assertEquals(interrupt, Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `captured output is bounded while the full stream is drained`() {
        val process = CompletedProcess("0123456789".toByteArray(), exitCode = 0)

        val output = BoundedProcessOutput.run(
            startProcess = { process },
            timeoutMillis = 100,
            maximumOutputBytes = 4,
        )

        assertEquals("0123", output)
    }

    @Test
    fun `capture timeout destroys a process even when its output stream stays open`() {
        val process = BlockingProcess()

        val failure = assertThrows(java.io.IOException::class.java) {
            BoundedProcessOutput.run(
                startProcess = { process },
                timeoutMillis = 1,
                maximumOutputBytes = 4,
            )
        }

        assertTrue(failure.message.orEmpty().contains("timed out"))
        assertTrue(process.wasDestroyed.get())
    }

    @Test
    fun `output drain timeout closes a lingering stream after process exit`() {
        val process = ExitedProcessWithOpenOutput()

        val failure = assertThrows(java.io.IOException::class.java) {
            BoundedProcessOutput.run(
                startProcess = { process },
                timeoutMillis = 100,
                maximumOutputBytes = 4,
            )
        }

        assertTrue(failure.message.orEmpty().contains("output did not close"))
        assertTrue(process.output.wasClosed.get())
    }

    @Test
    fun `nonzero exit is reported after output is drained`() {
        val failure = assertThrows(java.io.IOException::class.java) {
            BoundedProcessOutput.run(
                startProcess = { CompletedProcess("diagnostic".toByteArray(), exitCode = 7) },
                timeoutMillis = 100,
                maximumOutputBytes = 32,
            )
        }

        assertTrue(failure.message.orEmpty().contains("exit code 7"))
    }

    @Test
    fun `nonzero exit can be returned to caller with bounded diagnostic output`() {
        val process = CompletedProcess("diagnostic".toByteArray(), exitCode = 7)
        val output = BoundedProcessOutput.run(
            startProcess = { process },
            timeoutMillis = 100,
            maximumOutputBytes = 4,
            failOnNonZeroExit = false,
        )
        assertEquals("diag", output)
    }

    @Test
    fun `timeout uses caller safe message and terminates process`() {
        val process = BlockingProcess()
        val failure = assertThrows(java.io.IOException::class.java) {
            BoundedProcessOutput.run(
                startProcess = { process },
                timeoutMillis = 1,
                maximumOutputBytes = 4,
                timeoutMessage = "Safe command timeout",
            )
        }
        assertEquals("Safe command timeout", failure.message)
        assertTrue(process.wasDestroyed.get())
    }

    @Test
    fun `invalid budgets reject before launch and zero retention drains all bytes`() {
        listOf(0L to 1, 1L to -1).forEach { (timeout, limit) ->
            assertThrows(IllegalArgumentException::class.java) {
                BoundedProcessOutput.run({ error("unexpected launch") }, timeout, limit)
            }
        }
        val process = CompletedProcess(ByteArray(4096) { 1 }, exitCode = 0)
        assertEquals("", BoundedProcessOutput.run({ process }, 100, 0))
        assertEquals(0, process.inputStream.available())
    }

    @Test
    fun `interruption during forced termination retries the wait and restores interrupt status`() {
        var waits = 0
        val process = object : CompletedProcess(byteArrayOf(), exitCode = 1) {
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                waits++
                if (waits <= 2) throw InterruptedException()
                return true
            }
            override fun isAlive() = waits < 3
        }

        try {
            val failure = assertThrows(java.io.IOException::class.java) {
                BoundedProcessOutput.run({ process }, 100, 1)
            }
            assertTrue(failure.cause is InterruptedException)
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(3, waits)
        } finally {
            Thread.interrupted()
        }
    }

    private open class CompletedProcess(
        bytes: ByteArray,
        private val exitCode: Int,
    ) : Process() {
        private val input = ByteArrayInputStream(bytes)
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = input
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = exitCode
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = exitCode
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class BlockingProcess : Process() {
        val wasDestroyed = AtomicBoolean(false)
        private val outputReleased = java.util.concurrent.CountDownLatch(1)
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                outputReleased.await()
                return -1
            }
        }
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = if (wasDestroyed.get()) 1 else throw IllegalThreadStateException()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = false
        override fun exitValue(): Int = if (wasDestroyed.get()) 1 else throw IllegalThreadStateException()
        override fun destroy() {
            wasDestroyed.set(true)
            outputReleased.countDown()
        }
        override fun destroyForcibly(): Process = this.also { destroy() }
        override fun isAlive(): Boolean = !wasDestroyed.get()
    }

    private class ExitedProcessWithOpenOutput : Process() {
        val output = BlockingInputStream()
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = output
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class BlockingInputStream : InputStream() {
        val wasClosed = AtomicBoolean(false)
        private val outputReleased = java.util.concurrent.CountDownLatch(1)
        override fun read(): Int {
            outputReleased.await()
            return -1
        }

        override fun close() {
            wasClosed.set(true)
            outputReleased.countDown()
        }
    }
}
