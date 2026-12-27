package ru.ozero.enginesingbox

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class AndroidPsiphonSupportTest {
    @Test
    fun api24UsesDestroyAndApi26UsesForceStop() {
        val legacy = Child()
        forceStopPsiphon(legacy, 24)
        assertEquals(1, legacy.destroyed)
        assertEquals(0, legacy.forced)
        val modern = Child()
        forceStopPsiphon(modern, 26)
        assertEquals(0, modern.destroyed)
        assertEquals(1, modern.forced)
    }

    private class Child : Process() {
        var destroyed = 0
        var forced = 0
        override fun destroy() {
            destroyed++
        }

        override fun destroyForcibly(): Process {
            forced++
            return this
        }

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream() = ByteArrayInputStream(byteArrayOf())
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = 0
    }
}
