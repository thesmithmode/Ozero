package ru.ozero.desktop.engines.byedpi

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ByeDpiStartupBindOutputTest {
    @Test
    fun `recognizes only the pinned child listener errors on Windows and Unix`() {
        for (line in listOf("bind: 10048", "bind: Address already in use")) {
            val input = FiniteOutput("$line\n".toByteArray())
            val process = JvmManagedByeDpiProcess(OutputProcess(input))
            process.drainOutputWithoutLogging()
            assertTrue(input.drained.await(5, TimeUnit.SECONDS))
            assertTrue(process.reportedLocalBindCollision(), line)
        }
        for (line in listOf(
            "bind: 10013", "bind: 10048 extra", "connect: 10048", "some bind: 10048",
            "bind: Permission denied", "bind: 100480", "error: Address already in use",
        )) {
            assertFalse(isByeDpiLocalBindCollision(line), line)
        }
        assertTrue(isByeDpiLocalBindCollision("bind: 10013", windows = true))
        assertFalse(isByeDpiLocalBindCollision("connect: 10013", windows = true))
        assertFalse(isByeDpiLocalBindCollision("bind: 10013 extra", windows = true))
    }

    @Test
    fun `truncated lines are ignored and later complete lines are still drained`() {
        val output = "x".repeat(5_000) + "bind: 10048\n" + "bind: Address already in use\n"
        val input = FiniteOutput(output.toByteArray())
        val process = JvmManagedByeDpiProcess(OutputProcess(input))
        process.drainOutputWithoutLogging()
        assertTrue(input.drained.await(5, TimeUnit.SECONDS))
        assertTrue(process.reportedLocalBindCollision())

        val truncatedInput = FiniteOutput(("x".repeat(5_000) + "bind: 10048\n").toByteArray())
        val truncatedOnly = JvmManagedByeDpiProcess(OutputProcess(truncatedInput))
        truncatedOnly.drainOutputWithoutLogging()
        assertTrue(truncatedInput.drained.await(5, TimeUnit.SECONDS))
        assertFalse(truncatedOnly.reportedLocalBindCollision())
    }

    @Test
    fun `output held open by another process does not block bind classification indefinitely`() {
        val release = CountDownLatch(1)
        val input = object : InputStream() {
            override fun read(): Int {
                release.await(5, TimeUnit.SECONDS)
                return -1
            }
        }
        val process = JvmManagedByeDpiProcess(OutputProcess(input))
        try {
            process.drainOutputWithoutLogging()
            val start = System.nanoTime()
            assertFalse(process.reportedLocalBindCollision())
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000)
        } finally {
            release.countDown()
        }
    }

    private class FiniteOutput(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        val drained = CountDownLatch(1)

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also { if (it < 0) drained.countDown() }
    }

    private class OutputProcess(private val output: InputStream) : Process() {
        override fun pid(): Long = 42
        override fun onExit(): CompletableFuture<Process> = CompletableFuture.completedFuture(this)
        override fun isAlive(): Boolean = false
        override fun exitValue(): Int = 1
        override fun waitFor(): Int = 1
        override fun destroy() = Unit
        override fun getOutputStream(): OutputStream = error("No stdin expected")
        override fun getInputStream(): InputStream = output
        override fun getErrorStream(): InputStream = error("stderr is redirected to stdout")
    }
}
