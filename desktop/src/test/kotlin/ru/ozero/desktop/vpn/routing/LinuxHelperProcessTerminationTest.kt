package ru.ozero.desktop.vpn.routing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxHelperProcessTerminationTest {
    @Test
    fun `waits for forced termination before allowing route cleanup`() {
        val process = FakeProcess(waitResults = listOf(false, true))

        assertTrue(terminateLinuxHelperProcess(process, gracefulWaitMillis = 1, forcedWaitMillis = 1))
        assertEquals(1, process.destroyCalls)
        assertEquals(1, process.forceCalls)
        assertFalse(process.isAlive())
    }

    @Test
    fun `reports an unconfirmed helper process termination`() {
        val process = FakeProcess(waitResults = listOf(false, false))

        assertFalse(terminateLinuxHelperProcess(process, gracefulWaitMillis = 1, forcedWaitMillis = 1))
        assertEquals(1, process.destroyCalls)
        assertEquals(1, process.forceCalls)
        assertTrue(process.isAlive())
    }

    @Test
    fun `graceful exit avoids force and makes repeated termination a no-op`() {
        val process = FakeProcess(waitResults = listOf(true))

        assertTrue(terminateLinuxHelperProcess(process))
        assertTrue(terminateLinuxHelperProcess(process))
        assertEquals(1, process.destroyCalls)
        assertEquals(0, process.forceCalls)
    }

    @Test
    fun `invalid timeouts leave a running helper untouched`() {
        val process = FakeProcess(waitResults = emptyList())

        assertThrows(IllegalArgumentException::class.java) {
            terminateLinuxHelperProcess(process, gracefulWaitMillis = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            terminateLinuxHelperProcess(process, forcedWaitMillis = -1)
        }
        assertEquals(0, process.destroyCalls)
        assertEquals(0, process.forceCalls)
    }

    private class FakeProcess(private val waitResults: List<Boolean>) : Process() {
        private var waitCount = 0
        var destroyCalls = 0
            private set
        var forceCalls = 0
            private set
        private var alive = true
            private set

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = if (alive) throw InterruptedException() else 0
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0

        override fun destroy() {
            destroyCalls++
        }

        override fun destroyForcibly(): Process {
            forceCalls++
            return this
        }

        override fun isAlive(): Boolean = alive

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            val stopped = waitResults.getOrElse(waitCount++) { false }
            if (stopped) alive = false
            return stopped
        }
    }
}
