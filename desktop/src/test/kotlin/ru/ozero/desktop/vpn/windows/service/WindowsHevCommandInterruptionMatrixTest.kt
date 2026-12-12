package ru.ozero.desktop.vpn.windows.service

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource

class WindowsHevCommandInterruptionMatrixTest {
    @ParameterizedTest(name = "interrupt during {0}, stream close throws={1}, force failure={2}")
    @MethodSource("interruptions")
    fun `interruption stops the child and unblocks its output reader despite secondary failures`(
        phase: String,
        closeFails: Boolean,
        forceFailure: String,
    ) {
        val child = FakeCommand(phase, closeFails, forceFailure)
        try {
            val error = assertThrows(InterruptedException::class.java) { awaitWindowsCommand(child, 250) }
            assertTrue(Thread.currentThread().isInterrupted)
            if (phase == "wait") assertEquals("wait", error.message)
        } finally {
            Thread.interrupted()
            child.release.countDown()
        }
        assertTrue(child.finished.await(2, TimeUnit.SECONDS))
        assertTrue(child.closed.get())
        assertEquals(1, child.forceAttempts)
        assertEquals(if (phase == "wait") listOf(250L, 1_000L) else listOf(250L), child.waits)
    }

    private class FakeCommand(
        private val phase: String,
        private val closeFails: Boolean,
        private val forceFailure: String,
    ) : Process() {
        val waits = mutableListOf<Long>()
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val closed = AtomicBoolean()
        var forceAttempts = 0
        private val reading = CountDownLatch(1)
        private val stream = object : InputStream() {
            override fun read(): Int {
                reading.countDown()
                try {
                    release.await()
                    return -1
                } finally {
                    finished.countDown()
                }
            }

            override fun close() {
                closed.set(true)
                release.countDown()
                if (closeFails) throw IOException("close")
            }
        }

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = stream
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int = error("Unexpected unlimited wait")

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waits += unit.toMillis(timeout)
            if (waits.size == 1) {
                check(reading.await(2, TimeUnit.SECONDS))
                if (phase == "wait") throw InterruptedException("wait")
                Thread.currentThread().interrupt()
                return true
            }
            if (forceFailure == "wait") throw InterruptedException("second wait")
            return true
        }

        override fun exitValue(): Int = error("Exit code unavailable")
        override fun isAlive() = false
        override fun destroy() = error("Unexpected graceful stop")

        override fun destroyForcibly(): Process {
            forceAttempts++
            if (forceFailure == "destroy") throw IOException("destroy")
            return this
        }
    }

    companion object {
        @JvmStatic
        fun interruptions() = listOf(false, true).flatMap { closeFails ->
            listOf("none", "destroy", "wait").map { Arguments.of("wait", closeFails, it) } +
                Arguments.of("join", closeFails, "none")
        }
    }
}
