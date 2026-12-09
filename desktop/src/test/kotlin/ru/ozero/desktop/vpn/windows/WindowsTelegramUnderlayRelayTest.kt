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
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

private fun defaultReadyFrame(): String {
    val token = ByteArray(32) { 7 }
    val encodedToken = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
    return "READY 43210 $encodedToken"
}

class WindowsTelegramUnderlayRelayTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `relay installs one permit and releases it on helper exit`() {
        val fixture = Fixture(temp)
        val session = fixture.session()
        assertTrue(fixture.commands.poll(2, TimeUnit.SECONDS)!!.contains("\"interfaceIndex\":12"))

        fixture.helper.emit("FLOW 17 12 192.168.10.20 50123 149.154.175.50 443")

        assertEquals("ALLOW 17", fixture.commands.poll(2, TimeUnit.SECONDS))
        assertEquals(1, fixture.installed.get())
        assertEquals(0, fixture.closed.get())
        session.close()
        session.close()

        assertEquals(1, fixture.closed.get())
        assertFalse(Files.exists(fixture.runtimeDirectory))
    }

    @Test
    fun `relay denies invalid and duplicate flow events while releasing duplicate permit`() {
        val fixture = Fixture(temp)
        val session = fixture.session()
        fixture.commands.poll(2, TimeUnit.SECONDS)

        fixture.helper.emit("FLOW 21 99 192.168.10.20 50123 149.154.175.50 443")
        assertEquals("DENY 21", fixture.commands.poll(2, TimeUnit.SECONDS))
        assertEquals(0, fixture.installed.get())

        val valid = "FLOW 22 12 192.168.10.20 50123 149.154.175.50 443"
        fixture.helper.emit(valid)
        assertEquals("ALLOW 22", fixture.commands.poll(2, TimeUnit.SECONDS))
        fixture.helper.emit("FLOW 23 12 192.168.10.20 50123 149.154.175.50 443")
        assertEquals("DENY 23", fixture.commands.poll(2, TimeUnit.SECONDS))
        assertEquals(2, fixture.installed.get())
        assertEquals(1, fixture.closed.get())

        session.close()

        assertEquals(2, fixture.closed.get())
        assertFalse(Files.exists(fixture.runtimeDirectory))
    }

    @Test
    fun `relay denies flow when permit installation fails`() {
        val fixture = Fixture(temp, failPermit = true)
        val session = fixture.session()
        fixture.commands.poll(2, TimeUnit.SECONDS)

        fixture.helper.emit("FLOW 31 12 192.168.10.20 50123 149.154.175.50 443")

        assertEquals("DENY 31", fixture.commands.poll(2, TimeUnit.SECONDS))
        assertEquals(0, fixture.installed.get())
        assertEquals(0, fixture.closed.get())
        session.close()
        assertFalse(Files.exists(fixture.runtimeDirectory))
    }

    @Test
    fun `helper closed event releases only its exact permit and retains other flow leases`() {
        val fixture = Fixture(temp)
        val closedPorts = Collections.synchronizedList(mutableListOf<Int>())
        val firstCloseCompleted = CountDownLatch(1)
        val session = fixture.session { flow ->
            AutoCloseable {
                closedPorts += flow.localPort
                firstCloseCompleted.countDown()
            }
        }
        var completed = false
        try {
            fixture.commands.poll(2, TimeUnit.SECONDS)
            fixture.helper.emit("FLOW 41 12 192.168.10.20 50123 149.154.175.50 443")
            assertEquals("ALLOW 41", fixture.commands.poll(2, TimeUnit.SECONDS))
            fixture.helper.emit("FLOW 43 12 192.168.10.20 50124 149.154.175.50 443")
            assertEquals("ALLOW 43", fixture.commands.poll(2, TimeUnit.SECONDS))

            fixture.helper.emit("CLOSED 999")
            fixture.helper.emit("CLOSED 41")
            assertTrue(firstCloseCompleted.await(2, TimeUnit.SECONDS))
            assertEquals(listOf(50123), closedPorts.toList())

            session.close()
            completed = true

            assertEquals(listOf(50123, 50124), closedPorts.toList())
            assertFalse(Files.exists(fixture.runtimeDirectory))
        } finally {
            if (!completed) runCatching(session::close)
        }
    }

    @Test
    fun `helper closed event retries failed permit cleanup before session shutdown`() {
        val fixture = Fixture(temp)
        val closeAttempts = AtomicInteger()
        val cleanupCompleted = CountDownLatch(1)
        val session = fixture.session {
            AutoCloseable {
                if (closeAttempts.incrementAndGet() == 1) {
                    throw IOException("transient flow permit cleanup failure")
                }
                cleanupCompleted.countDown()
            }
        }
        var completed = false
        try {
            fixture.commands.poll(2, TimeUnit.SECONDS)
            fixture.helper.emit("FLOW 42 12 192.168.10.20 50124 149.154.175.50 443")
            assertEquals("ALLOW 42", fixture.commands.poll(2, TimeUnit.SECONDS))

            fixture.helper.emit("CLOSED 42")
            assertTrue(cleanupCompleted.await(2, TimeUnit.SECONDS))
            session.close()
            completed = true

            assertEquals(2, closeAttempts.get())
            assertFalse(fixture.helper.isAlive)
            assertFalse(Files.exists(fixture.runtimeDirectory))
        } finally {
            if (!completed) runCatching(session::close)
        }
    }

    @Test
    fun `session shutdown attempts every retained permit and preserves both cleanup failures`() {
        val fixture = Fixture(temp)
        val closeAttempts = Collections.synchronizedMap(mutableMapOf<Int, Int>())
        val session = fixture.session { flow ->
            AutoCloseable {
                val attempts = closeAttempts.getOrDefault(flow.localPort, 0) + 1
                closeAttempts[flow.localPort] = attempts
                if (attempts == 1) throw IOException("permit-${flow.localPort} cleanup failed")
            }
        }
        var completed = false
        try {
            fixture.commands.poll(2, TimeUnit.SECONDS)
            fixture.helper.emit("FLOW 51 12 192.168.10.20 50125 149.154.175.50 443")
            assertEquals("ALLOW 51", fixture.commands.poll(2, TimeUnit.SECONDS))
            fixture.helper.emit("FLOW 52 12 192.168.10.20 50126 149.154.175.50 443")
            assertEquals("ALLOW 52", fixture.commands.poll(2, TimeUnit.SECONDS))

            val failure = assertThrows(IOException::class.java) { session.close() }

            val aggregate = failure.cause
            assertTrue(aggregate is IOException)
            val cleanupFailure = aggregate?.cause
            assertEquals(
                setOf("permit-50125 cleanup failed", "permit-50126 cleanup failed"),
                (listOfNotNull(cleanupFailure?.message) + cleanupFailure?.suppressed.orEmpty().map { it.message })
                    .toSet(),
            )
            assertEquals(mapOf(50125 to 2, 50126 to 2), closeAttempts.toMap())
            assertFalse(Files.exists(fixture.runtimeDirectory))

            session.close()
            assertEquals(mapOf(50125 to 2, 50126 to 2), closeAttempts.toMap())
            completed = true
        } finally {
            if (!completed) runCatching(session::close)
        }
    }

    @Test
    fun `helper exit retains failed flow cleanup and session shutdown retries the lease`() {
        val fixture = Fixture(temp)
        val closeAttempts = AtomicInteger()
        val firstCleanupFinished = CountDownLatch(1)
        val session = fixture.session {
            AutoCloseable {
                if (closeAttempts.incrementAndGet() == 1) {
                    try {
                        throw IOException("permit cleanup failed as helper exited")
                    } finally {
                        firstCleanupFinished.countDown()
                    }
                }
            }
        }
        var completed = false
        try {
            fixture.commands.poll(2, TimeUnit.SECONDS)
            fixture.helper.emit("FLOW 61 12 192.168.10.20 50127 149.154.175.50 443")
            assertEquals("ALLOW 61", fixture.commands.poll(2, TimeUnit.SECONDS))

            fixture.helper.destroy()
            assertTrue(firstCleanupFinished.await(2, TimeUnit.SECONDS))
            val failure = assertThrows(IOException::class.java) { session.close() }

            assertTrue(failure.cause?.message.orEmpty().contains("Could not release all Windows TGWSS WFP leases"))
            assertEquals(2, closeAttempts.get())
            assertFalse(fixture.helper.isAlive)
            assertFalse(Files.exists(fixture.runtimeDirectory))
            session.close()
            completed = true
        } finally {
            if (!completed) runCatching(session::close)
        }
    }

    @Test
    fun `invalid readiness metadata fails initialization and still removes runtime directory`() {
        val runtimeDirectory = Files.createDirectory(temp.resolve("runtime"))
        val helper = FakeHelper("READY 0 invalid-token")
        val session = WindowsTelegramUnderlayRelay.Session(
            helper,
            runtimeDirectory,
            interfaceIndex = 12,
            installFlowPermit = { error("No flow permit is expected before readiness") },
        )

        val failure = assertThrows(ExecutionException::class.java) { session.initialize() }

        assertTrue(failure.cause is IOException)
        session.close()

        assertFalse(Files.exists(runtimeDirectory))
    }

    private class Fixture(parent: Path, private val failPermit: Boolean = false) {
        val runtimeDirectory = Files.createDirectory(parent.resolve("runtime"))
        val helper = FakeHelper()
        val commands = helper.commands
        val installed = AtomicInteger()
        val closed = AtomicInteger()

        fun session(permit: ((WindowsEgressGuard.UnderlayFlow) -> AutoCloseable)? = null) =
            WindowsTelegramUnderlayRelay.Session(
                helper,
                runtimeDirectory,
                interfaceIndex = 12,
                installFlowPermit = { flow ->
                    if (permit != null) {
                        permit(flow)
                    } else {
                        if (failPermit) error("simulated flow permit install failure")
                        installed.incrementAndGet()
                        AutoCloseable { closed.incrementAndGet() }
                    }
                },
            ).also { it.initialize() }
    }

    private class FakeHelper(private val readyFrame: String = defaultReadyFrame()) : Process() {
        private val controlInput = PipedInputStream()
        private val controlOutput = PipedOutputStream(controlInput)
        private val commandBuffer = ByteArrayOutputStream()
        val commands = LinkedBlockingQueue<String>()
        private val errorInput = ByteArrayInputStream(byteArrayOf())
        private val alive = AtomicInteger(1)

        private val output = object : OutputStream() {
            override fun write(value: Int) {
                if (value == '\n'.code) {
                    val line = commandBuffer.toString(StandardCharsets.US_ASCII.name())
                    commandBuffer.reset()
                    commands.offer(line)
                    if (line.startsWith("{")) {
                        val ready = "$readyFrame\n"
                        controlOutput.write(ready.toByteArray(StandardCharsets.US_ASCII))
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
        override fun getErrorStream(): InputStream = errorInput
        override fun waitFor(): Int {
            alive.set(0)
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (alive.get() == 0) return true
            output.close()
            return true
        }
        override fun exitValue(): Int = if (alive.get() == 0) 0 else throw IllegalThreadStateException()
        override fun destroy() {
            output.close()
        }
        override fun destroyForcibly(): Process {
            output.close()
            return this
        }
        override fun isAlive(): Boolean = alive.get() == 1
    }
}
