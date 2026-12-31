package ru.ozero.engineopera

import org.junit.jupiter.api.Test
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OperaProcessCompatTest {
    @Test
    fun `Android 24 and 25 can inspect and stop a child without API 26 Process methods`() {
        for (sdkInt in 24..25) {
            val process = OldAndroidProcess()
            assertTrue(OperaProcessCompat.isAlive(process, sdkInt))
            assertFalse(OperaProcessCompat.waitForExit(process, 0, sdkInt))
            assertFalse(OperaProcessCompat.waitForExit(process, Long.MIN_VALUE, sdkInt))
            OperaProcessCompat.forceStop(process, sdkInt)
            assertEquals(1, process.destroyCalls)
            assertFalse(OperaProcessCompat.isAlive(process, sdkInt))
            assertTrue(OperaProcessCompat.waitForExit(process, 0, sdkInt))
        }
    }

    @Test
    fun `legacy timed wait polls until the child exits`() {
        val process = OldAndroidProcess(alivePolls = 1)

        assertTrue(OperaProcessCompat.waitForExit(process, 5_000, 24))
        assertEquals(0, process.destroyCalls)
    }

    private class OldAndroidProcess(private var alivePolls: Int = Int.MAX_VALUE) : Process() {
        var destroyCalls = 0
            private set

        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream() = byteArrayOf().inputStream()
        override fun getErrorStream() = byteArrayOf().inputStream()
        override fun waitFor(): Int = error("An unbounded wait would hang")
        override fun exitValue(): Int {
            if (alivePolls > 0) {
                alivePolls--
                throw IllegalThreadStateException("still running")
            }
            return 0
        }
        override fun destroy() {
            destroyCalls++
            alivePolls = 0
        }

        override fun isAlive(): Boolean = throw NoSuchMethodError("Android 26")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = throw NoSuchMethodError("Android 26")
        override fun destroyForcibly(): Process = throw NoSuchMethodError("Android 26")
    }
}
