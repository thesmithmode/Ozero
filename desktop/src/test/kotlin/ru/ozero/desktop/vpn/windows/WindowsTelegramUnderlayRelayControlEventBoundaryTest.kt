package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WindowsTelegramUnderlayRelayControlEventBoundaryTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `duplicate lease id with a different tuple releases the new permit and keeps the original`() {
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val helper = FakeHelper()
        val installed = AtomicInteger()
        val closed = AtomicInteger()
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) {
            installed.incrementAndGet()
            AutoCloseable { closed.incrementAndGet() }
        }.also { it.initialize() }
        helper.commands.poll(2, TimeUnit.SECONDS)

        helper.emit("FLOW 77 12 192.168.10.20 50123 149.154.175.50 443")
        assertEquals("ALLOW 77", helper.commands.poll(2, TimeUnit.SECONDS))
        helper.emit("FLOW 77 12 192.168.10.20 50124 149.154.175.50 443")

        assertEquals("DENY 77", helper.commands.poll(2, TimeUnit.SECONDS))
        assertEquals(2, installed.get())
        assertEquals(1, closed.get())

        session.close()

        assertEquals(2, closed.get())
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `unknown helper control event tears down the session and runtime directory`() {
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val helper = FakeHelper()
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) {
            error("No flow permit should be installed")
        }.also { it.initialize() }
        helper.commands.poll(2, TimeUnit.SECONDS)

        helper.emit("UNEXPECTED event")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (helper.isAlive && System.nanoTime() < deadline) Thread.yield()
        session.close()

        assertFalse(helper.isAlive)
        assertFalse(Files.exists(directory))
    }

    private class FakeHelper : Process() {
        private val controlInput = PipedInputStream()
        private val controlOutput = PipedOutputStream(controlInput)
        private val commandBuffer = ByteArrayOutputStream()
        val commands = LinkedBlockingQueue<String>()
        private val alive = AtomicInteger(1)

        private val output = object : OutputStream() {
            override fun write(value: Int) {
                if (value == '\n'.code) {
                    val line = commandBuffer.toString(StandardCharsets.US_ASCII.name())
                    commandBuffer.reset()
                    commands.offer(line)
                    if (line.startsWith("{")) {
                        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
                        controlOutput.write("READY 43210 $token\n".toByteArray(StandardCharsets.US_ASCII))
                        controlOutput.flush()
                    }
                } else {
                    commandBuffer.write(value)
                }
            }

            override fun close() {
                if (alive.getAndSet(0) == 1) controlOutput.close()
            }
        }

        fun emit(line: String) {
            controlOutput.write((line + "\n").toByteArray(StandardCharsets.US_ASCII))
            controlOutput.flush()
        }

        override fun getOutputStream(): OutputStream = output
        override fun getInputStream(): InputStream = controlInput
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
        override fun waitFor(): Int {
            output.close()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            output.close()
            return true
        }
        override fun exitValue(): Int = if (alive.get() == 0) 0 else throw IllegalThreadStateException()
        override fun destroy() {
            output.close()
        }
        override fun destroyForcibly(): Process = this.also { output.close() }
        override fun isAlive(): Boolean = alive.get() == 1
    }
}
