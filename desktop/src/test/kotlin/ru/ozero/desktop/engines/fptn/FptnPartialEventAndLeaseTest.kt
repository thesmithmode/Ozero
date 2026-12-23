package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class FptnPartialEventAndLeaseTest {
    @Test
    fun `available-only reads do not wait for a partial native event`() {
        val reader = object : BufferedReader("partial".reader()) {
            override fun ready(): Boolean = false

            override fun read(): Int = error("An unavailable event must not be read")
        }
        assertNull(readBoundedFptnEvent(reader, 32, availableOnly = true))
    }

    @Test
    fun `available complete native events preserve the next event`() {
        val reader = "READY\r\nERROR\n".reader().buffered()
        assertEquals("READY", readBoundedFptnEvent(reader, 6, availableOnly = true))
        assertEquals("ERROR", readBoundedFptnEvent(reader, 6, availableOnly = true))
        assertNull(readBoundedFptnEvent(reader, 6, availableOnly = true))
    }

    @Test
    fun `lease cleanup retries only the lease that failed`() {
        var routes = 0
        var tun = 0
        val failure = IOException("tun close failed")
        val session = FptnRunnerSession(
            StoppedProcess(),
            "".reader().buffered(),
            ByteArrayOutputStream(),
            AutoCloseable { routes++ },
            AutoCloseable {
                tun++
                if (tun == 1) throw failure
            },
            Path.of("."),
            null,
        )

        session.releaseRouteLease()
        assertSame(failure, assertThrows(IOException::class.java) { session.releaseTunLease() })
        session.releaseRouteLease()
        session.releaseTunLease()
        session.releaseTunLease()
        assertEquals(1, routes)
        assertEquals(2, tun)
    }

    private class StoppedProcess : Process() {
        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int = 0
        override fun exitValue(): Int = 0
        override fun destroy() = Unit
    }
}
