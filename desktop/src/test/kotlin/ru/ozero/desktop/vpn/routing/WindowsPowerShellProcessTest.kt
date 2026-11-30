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

    private class FakeProcess(
        private val retriesBeforeExit: Int,
        private val interruptFirstWait: Boolean = false,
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
