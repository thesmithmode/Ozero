package ru.ozero.desktop

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

internal class LinuxDesktopTraySessionTest {
    @Test
    fun `localized presentation is framed without splitting labels and only current actions are sent`() {
        val process = TrayProcess("SHOW\nPOWER\tCANCEL\nQUIT\n")
        val session = process.session()
        val labels = listOf("Открыть", "取消", "Quit\tLabel", "Ozero VPN · attendre")
        session.update(DesktopPowerAction.CANCEL, labels[0], labels[1], labels[2], labels[3])
        session.update(DesktopPowerAction.BUSY, labels[0], labels[1], labels[2], labels[3])
        val lines = process.sent.toString(Charsets.UTF_8).trimEnd().lines()
        assertEquals(2, lines.size)
        for ((index, expected) in listOf("CANCEL" to "1", "BUSY" to "0").withIndex()) {
            val fields = lines[index].split("\t")
            assertEquals(listOf(expected.first, expected.second), fields.take(2))
            assertEquals(labels, fields.drop(2).map { String(Base64.getDecoder().decode(it), Charsets.UTF_8) })
        }
        assertEquals("SHOW", session.readEvent())
        assertEquals("POWER\tCANCEL", session.readEvent())
        assertEquals("QUIT", session.readEvent())
        assertNull(session.readEvent())
        session.close()
    }

    @Test
    fun `shutdown retires owned child once even when normal termination has not exited`() {
        val process = TrayProcess(ignoreDestroy = true)
        val session = process.session()
        session.close()
        session.close()
        assertFalse(process.isAlive)
        assertEquals(1, process.destroyed)
        assertEquals(1, process.forced)
        session.update(DesktopPowerAction.START, "Show", "Connect", "Quit", "Ready")
        assertEquals(0, process.sent.size())
    }

    @Test
    fun `oversized presentation is rejected before writing to the child`() {
        val process = TrayProcess()
        process.session().use { session ->
            assertThrows(IllegalArgumentException::class.java) {
                session.update(DesktopPowerAction.START, "x".repeat(4096), "Connect", "Quit", "Ready")
            }
            assertEquals(0, process.sent.size())
        }
    }

    private class TrayProcess(events: String = "", private val ignoreDestroy: Boolean = false) : Process() {
        val sent = ByteArrayOutputStream()
        private val received = ByteArrayInputStream(events.toByteArray())
        private var alive = true
        var destroyed = 0
            private set
        var forced = 0
            private set

        override fun getOutputStream() = sent
        override fun getInputStream() = received
        override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
        override fun waitFor() = 0
        override fun exitValue() = if (alive) throw IllegalThreadStateException() else 0
        override fun isAlive() = alive

        fun session() = LinuxDesktopTraySession(this) {
            ++destroyed
            if (!ignoreDestroy) alive = false
            if (alive) {
                ++forced
                alive = false
            }
        }

        override fun destroy(): Unit = error("Stream-closing Process.destroy must not run on the UI thread")

        override fun destroyForcibly(): Process = error("Stream-closing Process.destroyForcibly is not needed")
    }
}
