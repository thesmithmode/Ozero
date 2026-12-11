package ru.ozero.desktop.vpn.windows.service

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WindowsHevProcessWaitBoundaryTest {
    @Test
    fun `process timeout is honored even when stdout read blocks`() {
        val process = HungOutputProcess()
        val started = System.nanoTime()

        val result = awaitWindowsCommand(process, timeoutMillis = 25)

        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertTrue(!result.completed)
        assertNull(result.exitCode)
        assertEquals("", result.output)
        assertTrue(process.wasDestroyed.get())
        assertTrue(result.terminated)
        assertTrue(process.stream.wasClosed.get())
        assertTrue(elapsedMillis < 2_000, "hung output exceeded timeout bound: ${elapsedMillis}ms")
    }

    @Test
    fun `result reports a child that survives forced termination`() {
        val process = ResistantProcess()

        val result = awaitWindowsCommand(process, timeoutMillis = 25)

        assertTrue(!result.completed)
        assertTrue(!result.terminated)
        assertNull(result.exitCode)
        assertTrue(process.forceRequested.get())
        assertTrue(process.isAlive)
        assertTrue(process.stream.wasClosed.get())
    }

    @Test
    fun `process output is fully drained but capped at 1024 bytes`() {
        val bytes = ByteArray(4096) { (it % 127).toByte() }
        val process = CompletedOutputProcess(bytes)

        val result = awaitWindowsCommand(process, timeoutMillis = 250)

        assertTrue(result.completed)
        assertEquals(0, result.exitCode)
        assertEquals(1024, result.output.toByteArray(Charsets.UTF_8).size)
        assertEquals(bytes.take(1024).toByteArray().toList(), result.output.toByteArray(Charsets.UTF_8).toList())
        assertEquals(bytes.size, process.stream.bytesRead)
    }

    private class HungOutputProcess : Process() {
        val wasDestroyed = AtomicBoolean(false)
        val stream = BlockingStream()

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stream
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = if (wasDestroyed.get()) 1 else throw IllegalThreadStateException()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = false
        override fun exitValue(): Int = if (wasDestroyed.get()) 1 else throw IllegalThreadStateException()
        override fun destroy() {
            wasDestroyed.set(true)
            stream.close()
        }
        override fun destroyForcibly(): Process = this.also { destroy() }
        override fun isAlive(): Boolean = !wasDestroyed.get()
    }

    private class BlockingStream : InputStream() {
        val wasClosed = AtomicBoolean(false)
        private val released = CountDownLatch(1)

        override fun read(): Int {
            released.await()
            return -1
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            released.await()
            return -1
        }

        override fun close() {
            wasClosed.set(true)
            released.countDown()
        }
    }

    private class CompletedOutputProcess(bytes: ByteArray) : Process() {
        val stream = CountingInputStream(bytes)

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stream
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = 0
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = false
    }

    private class ResistantProcess : Process() {
        val forceRequested = AtomicBoolean(false)
        val stream = BlockingStream()

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stream
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = throw IllegalThreadStateException()
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = false
        override fun exitValue(): Int = throw IllegalThreadStateException()
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this.also { forceRequested.set(true) }
        override fun isAlive(): Boolean = true
    }

    private class CountingInputStream(private val bytes: ByteArray) : InputStream() {
        var bytesRead: Int = 0
            private set

        override fun read(): Int = if (bytesRead >= bytes.size) -1 else bytes[bytesRead++].toInt() and 0xff

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (bytesRead >= bytes.size) return -1
            val count = minOf(length, bytes.size - bytesRead)
            bytes.copyInto(buffer, offset, bytesRead, bytesRead + count)
            bytesRead += count
            return count
        }
    }
}
