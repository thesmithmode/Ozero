package ru.ozero.desktop.vpn.windows

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class BoundedProcessOutputTest {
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

    private class CompletedProcess(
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
