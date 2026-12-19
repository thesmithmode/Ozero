package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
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
import org.junit.jupiter.api.Assertions.assertThrows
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

    @Test
    fun `malformed flow event fields are denied without leaking a permit`() {
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val helper = FakeHelper()
        val installed = AtomicInteger()
        val closed = AtomicInteger()
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) { flow ->
            installed.incrementAndGet()
            flow.validate(tunnelInterfaceIndex = 0)
            AutoCloseable { closed.incrementAndGet() }
        }.also { it.initialize() }
        helper.commands.poll(2, TimeUnit.SECONDS)

        listOf(
            "invalid flow id" to ("bad" to "FLOW bad 12 192.168.10.20 50123 149.154.175.50 443"),
            "non-positive flow id" to ("0" to "FLOW 0 12 192.168.10.20 50123 149.154.175.50 443"),
            "invalid interface index" to ("21" to "FLOW 21 nope 192.168.10.20 50123 149.154.175.50 443"),
            "non-positive interface index" to ("22" to "FLOW 22 0 192.168.10.20 50123 149.154.175.50 443"),
            "invalid local port" to ("23" to "FLOW 23 12 192.168.10.20 nope 149.154.175.50 443"),
            "invalid remote port" to ("24" to "FLOW 24 12 192.168.10.20 50123 149.154.175.50 nope"),
            "wrong remote port" to ("25" to "FLOW 25 12 192.168.10.20 50123 149.154.175.50 80"),
            "non-Telegram remote endpoint" to ("26" to "FLOW 26 12 192.168.10.20 50123 8.8.8.8 443"),
            "IPv6 local address" to ("29" to "FLOW 29 12 ::1 50123 149.154.175.50 443"),
            "invalid local address" to ("27" to "FLOW 27 12 192.168.10.020 50123 149.154.175.50 443"),
            "out-of-range local port" to ("28" to "FLOW 28 12 192.168.10.20 0 149.154.175.50 443"),
        ).forEach { (case, event) ->
            helper.emit(event.second)
            assertEquals("DENY ${event.first}", helper.commands.poll(2, TimeUnit.SECONDS), case)
        }

        assertEquals(0, installed.get())
        assertEquals(0, closed.get())
        session.close()
        assertEquals(0, closed.get())
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `failed permit cleanup retries each outstanding lease and reports both failures`() {
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val helper = FakeHelper()
        val attempts = AtomicInteger()
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) {
            AutoCloseable {
                val attempt = attempts.incrementAndGet()
                if (attempt <= 4) throw IOException("release $attempt")
            }
        }.also { it.initialize() }
        helper.commands.poll(2, TimeUnit.SECONDS)
        for (id in 1..2) {
            helper.emit("FLOW $id 12 192.168.10.20 ${50120 + id} 149.154.175.50 443")
            assertEquals("ALLOW $id", helper.commands.poll(2, TimeUnit.SECONDS))
        }

        val failure = assertThrows(IOException::class.java) { session.close() }
        val cleanup = requireNotNull(failure.cause)
        assertEquals("release 3", cleanup.cause?.message)
        assertEquals("release 4", cleanup.cause?.suppressed?.single()?.message)
        assertEquals("release 1", cleanup.suppressed.single().cause?.message)
        assertEquals(4, attempts.get())
        assertFalse(Files.exists(directory))

        val retry = assertThrows(IOException::class.java) { session.close() }
        assertEquals("release 1", retry.cause?.cause?.message)
        assertEquals(6, attempts.get())
        session.close()
        assertEquals(6, attempts.get())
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
