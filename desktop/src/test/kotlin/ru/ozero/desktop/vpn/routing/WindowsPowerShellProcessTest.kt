package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WindowsPowerShellProcessTest {
    @Test
    fun `timeout retries forced shutdown and waits for process exit before returning`() {
        val process = FakeProcess(retriesBeforeExit = 2)
        var outputCancelled = false

        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsPowerShellProcess.awaitCompletion(process, 1, TimeUnit.MILLISECONDS) {
                outputCancelled = true
            }
        }

        assertEquals("Windows route command timed out", failure.message)
        assertTrue(outputCancelled)
        assertEquals(2, process.forcefulShutdowns)
        assertFalse(process.isAlive)
    }

    @Test
    fun `interruption waits for forced process exit and restores interrupt flag`() {
        val process = FakeProcess(retriesBeforeExit = 1, interruptFirstWait = true)
        var outputCancelled = false

        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsPowerShellProcess.awaitCompletion(process, 1, TimeUnit.SECONDS) {
                outputCancelled = true
            }
        }

        assertEquals("Windows route command was interrupted", failure.message)
        assertTrue(outputCancelled)
        assertFalse(process.isAlive)
        assertTrue(Thread.currentThread().isInterrupted)
        Thread.interrupted()
    }

    @Test
    fun `timeout repeats forced cleanup until process termination is confirmed`() {
        val process = FakeProcess(retriesBeforeExit = 5)
        var outputCancelled = false

        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsPowerShellProcess.awaitCompletion(process, 1, TimeUnit.MILLISECONDS) {
                outputCancelled = true
            }
        }

        assertTrue(outputCancelled)
        assertEquals("Windows route command timed out", failure.message)
        assertEquals(5, process.forcefulShutdowns)
        assertFalse(process.isAlive)
    }

    @Test
    fun `command exiting during output cancellation needs no forced termination`() {
        val process = FakeProcess(retriesBeforeExit = 0)
        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsPowerShellProcess.awaitCompletion(process, 1, TimeUnit.MILLISECONDS) {
                assertTrue(process.waitFor(1, TimeUnit.MILLISECONDS))
            }
        }
        assertEquals("Windows route command timed out", failure.message)
        assertEquals(0, process.forcefulShutdowns)
    }

    @Test
    fun `failed forced stop still confirms exit and preserves only an actual interruption`() {
        for (error in listOf(InterruptedException(), IllegalStateException())) {
            val process = FakeProcess(retriesBeforeExit = 2, destroyError = error)
            try {
                val failure = assertThrows(RouteConfigurationException::class.java) {
                    WindowsPowerShellProcess.awaitCompletion(process, 1, TimeUnit.MILLISECONDS) {}
                }
                assertEquals("Windows route command timed out", failure.message)
                assertEquals(2, process.forcefulShutdowns)
                assertFalse(process.isAlive)
                assertEquals(error is InterruptedException, Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
        }
    }

    @Test
    fun `termination gives up after a fixed retry bound with unavailable PID`() {
        val process = FakeProcess(retriesBeforeExit = Int.MAX_VALUE)

        val failure = assertThrows(RouteConfigurationException::class.java) {
            WindowsPowerShellProcess.terminateAndConfirm(process, 5, TimeUnit.SECONDS)
        }

        assertEquals("Timed out terminating Windows route command process (pid=unknown)", failure.message)
        assertEquals(6, process.forcefulShutdowns)
        assertTrue(process.isAlive)
    }

    private class FakeProcess(
        private val retriesBeforeExit: Int,
        private val interruptFirstWait: Boolean = false,
        private val destroyError: Exception? = null,
    ) : Process() {
        private var alive = true
        private var firstWait = true
        private var waitsAfterForce = 0
        var forcefulShutdowns = 0
            private set

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = exitValue()
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() = Unit
        override fun isAlive(): Boolean = alive
        override fun destroyForcibly(): Process {
            forcefulShutdowns++
            if (forcefulShutdowns == 1 && destroyError != null) throw destroyError
            return this
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (firstWait) {
                firstWait = false
                if (interruptFirstWait) throw InterruptedException()
                return false
            }
            waitsAfterForce++
            if (waitsAfterForce >= retriesBeforeExit) alive = false
            return !alive
        }
    }
}
