package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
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

    @Test
    fun `command close failure retains both automatic permit cleanup errors and permits another retry`() {
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val helper = FakeHelper(failClose = true)
        val attempts = AtomicInteger()
        val session = WindowsTelegramUnderlayRelay.Session(
            helper, directory, 12, openSocket = { error("A closing relay must not attempt a connection") },
        ) {
            AutoCloseable {
                val attempt = attempts.incrementAndGet()
                if (attempt <= 2) throw IOException("permit $attempt")
            }
        }
        session.initialize()
        helper.commands.poll(2, TimeUnit.SECONDS)
        helper.emit(flow)
        assertEquals("ALLOW 99", helper.commands.poll(2, TimeUnit.SECONDS))

        val failure = assertThrows(IOException::class.java) { session.close() }
        val shutdown = requireNotNull(failure.cause)
        assertEquals("command close", shutdown.message)
        assertEquals(listOf("permit 2", "permit 1"), shutdown.suppressed.map { it.cause?.message })
        val closed = assertThrows(IllegalStateException::class.java) { session.connectTelegram(endpoint, 1) }
        assertEquals("Windows TGWSS underlay relay is closed", closed.message)
        assertFalse(Files.exists(directory))
        val retry = assertThrows(IOException::class.java) { session.close() }
        assertEquals("permit 1", retry.cause?.cause?.message)
        session.close()
        assertEquals(3, attempts.get())
    }

    private val endpoint = InetSocketAddress(InetAddress.getByAddress(byteArrayOf(-107, -102, -81, 50)), 443)
    private val flow = "FLOW 99 12 192.168.10.20 50123 149.154.175.50 443"
    private val reply = byteArrayOf(5, 2, 1, 0, 5, 0, 0, 1, -64, -88, 10, 20, -61, -53)

    private fun connectSession(
        socket: ScriptedSocket,
        release: () -> Unit,
    ): WindowsTelegramUnderlayRelay.Session {
        val helper = FakeHelper()
        val session = WindowsTelegramUnderlayRelay.Session(
            helper,
            Files.createTempDirectory(temp, "runtime"),
            12,
            openSocket = { socket },
        ) { AutoCloseable { release() } }
        session.initialize()
        helper.commands.poll(2, TimeUnit.SECONDS)
        helper.emit(flow)
        assertEquals("ALLOW 99", helper.commands.poll(2, TimeUnit.SECONDS))
        return session
    }

    @Test
    fun `unresolved and IPv6 destinations fail before opening a helper socket`() {
        val helper = FakeHelper()
        val session = WindowsTelegramUnderlayRelay.Session(
            helper,
            Files.createDirectory(temp.resolve("runtime")),
            12,
            openSocket = { error("No connection expected") },
        ) { error("No permit expected") }
        session.use {
            it.initialize()
            val unresolved = InetSocketAddress.createUnresolved("example.invalid", 443)
            val ipv6 = InetSocketAddress(InetAddress.getByAddress(ByteArray(16)), 443)
            for (target in listOf(unresolved, ipv6)) {
                assertThrows(IOException::class.java) { it.connectTelegram(target, 1) }
            }
        }
    }

    @Test
    fun `nonzero reserved byte in an otherwise valid CONNECT reply cannot claim the flow lease`() {
        val socket = ScriptedSocket(reply.copyOf().apply { this[6] = 1 })
        val releases = AtomicInteger()
        connectSession(socket) { releases.incrementAndGet() }.use { session ->
            val failure = assertThrows(IOException::class.java) { session.connectTelegram(endpoint, 100) }
            assertTrue(failure.message.orEmpty().contains("could not connect through the physical underlay"))
            assertTrue(socket.isClosed)
            assertEquals(0, releases.get())
        }
        assertEquals(1, releases.get())
    }

    @Test
    fun `partial SOCKS response reports EOF and suppresses socket cleanup error`() {
        val socket = ScriptedSocket(reply.copyOf(1)).apply { failClose = true }
        val releases = AtomicInteger()
        connectSession(socket) { releases.incrementAndGet() }.use { session ->
            val failure = assertThrows(IOException::class.java) { session.connectTelegram(endpoint, 100) }
            assertTrue(failure.message.orEmpty().contains("closed during SOCKS negotiation"))
            assertEquals("socket close", failure.suppressed.single().message)
            assertEquals(0, releases.get())
        }
        assertEquals(1, releases.get())
    }

    @Test
    fun `socket configuration failure releases the exact permit and retains both cleanup errors`() {
        val socket = ScriptedSocket(reply).apply {
            failClose = true
            onReset = { throw IllegalStateException("reset") }
        }
        val releases = AtomicInteger()
        connectSession(socket) {
            if (releases.incrementAndGet() == 1) throw IOException("permit close")
        }.use { session ->
            val failure = assertThrows(IOException::class.java) { session.connectTelegram(endpoint, 0) }
            val cause = requireNotNull(failure.cause)
            assertEquals("reset", cause.message)
            assertEquals(listOf("socket close", "permit close"), cause.suppressed.map { it.message })
            assertEquals(1, releases.get())
        }
        assertEquals(2, releases.get())
    }

    @Test
    fun `leased socket closes only once and keeps permit failure when delegate close also fails`() {
        for (failDelegate in listOf(false, true)) {
            val socket = ScriptedSocket(reply).apply { failClose = failDelegate }
            val releases = AtomicInteger()
            connectSession(socket) {
                if (releases.incrementAndGet() == 1) throw IOException("permit close")
            }.use { session ->
                val leased = session.connectTelegram(endpoint, 1)
                assertFalse(leased.isClosed)
                val failure = assertThrows(IOException::class.java) { leased.close() }
                assertTrue(leased.isClosed)
                val cause = requireNotNull(failure.cause)
                assertEquals(if (failDelegate) "socket close" else "permit close", cause.message)
                if (failDelegate) assertEquals("permit close", cause.suppressed.single().message)
                leased.close()
                assertEquals(1, socket.closeCount)
                assertEquals(1, releases.get())
            }
            assertEquals(2, releases.get())
        }
    }

    @Test
    fun `session shutdown during the handshake closes the delegated socket and releases the permit`() {
        val socket = ScriptedSocket(reply)
        val releases = AtomicInteger()
        val session = connectSession(socket) { releases.incrementAndGet() }
        socket.onReset = { session.close() }
        val leased = session.connectTelegram(endpoint, 1)
        assertTrue(leased.isClosed)
        assertEquals(1, socket.closeCount)
        leased.close()
        assertEquals(1, releases.get())
    }

    @Test
    fun `a helper still alive after forced shutdown retains its runtime and must not report a successful retry`() {
        val helper = FakeHelper().apply { delayExit = true }
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) { error("Unexpected permit") }
        try {
            session.initialize()
            repeat(2) {
                val failure = assertThrows(IOException::class.java) { session.close() }
                assertEquals(
                    "Windows TGWSS underlay helper did not exit after forced termination",
                    failure.cause?.message,
                )
                assertTrue(helper.isAlive)
                assertTrue(Files.isDirectory(directory))
            }
        } finally {
            helper.delayExit = false
            session.close()
        }
        assertFalse(helper.isAlive)
        assertFalse(Files.exists(directory))
        session.close()
    }

    @Test
    fun `force stop and runtime cleanup cannot mask command failure`() {
        val secondary = IOException("forced stop")
        val helper = FakeHelper(failClose = true, destroyFailure = secondary)
        val session = WindowsTelegramUnderlayRelay.Session(
            helper,
            Files.createTempDirectory(temp, "runtime"),
            12,
            removeRuntime = { throw IOException("cleanup") },
        ) { error("Unexpected permit") }
        session.initialize()
        val failure = assertThrows(IOException::class.java) { session.close() }
        val cause = requireNotNull(failure.cause)
        assertEquals("command close", cause.message)
        assertEquals(listOf("forced stop", "cleanup"), cause.suppressed.map { it.message })
    }

    @Test
    fun `runtime deletion failures preserve earlier shutdown errors`() {
        for (failClose in listOf(false, true)) {
            val helper = FakeHelper(failClose)
            val directory = Files.createTempDirectory(temp, "runtime")
            val session = WindowsTelegramUnderlayRelay.Session(
                helper,
                directory,
                12,
                removeRuntime = {
                    assertEquals(directory, it)
                    throw IOException("delete")
                },
            ) { error("Unexpected permit") }
            session.initialize()
            val failure = assertThrows(IOException::class.java) { session.close() }
            val cause = requireNotNull(failure.cause)
            assertEquals(if (failClose) "command close" else "delete", cause.message)
            if (failClose) assertEquals("delete", cause.suppressed.single().message)
            assertFalse(helper.isAlive)
        }
    }

    @Test
    fun `runtime deletion is retried after the helper has stopped`() {
        val helper = FakeHelper()
        val directory = Files.createTempDirectory(temp, "runtime")
        var attempts = 0
        val session = WindowsTelegramUnderlayRelay.Session(
            helper,
            directory,
            12,
            removeRuntime = {
                assertEquals(directory, it)
                attempts++
                if (attempts == 1) throw IOException("runtime busy")
                Files.delete(it)
            },
        ) { error("Unexpected permit") }
        session.initialize()

        val failure = assertThrows(IOException::class.java) { session.close() }
        assertEquals("runtime busy", failure.cause?.message)
        assertFalse(helper.isAlive)
        assertTrue(Files.isDirectory(directory))
        session.close()
        session.close()
        assertEquals(2, attempts)
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `invalid CLOSED identifiers do not release an existing lease before a valid event`() {
        val helper = FakeHelper()
        val released = AtomicInteger()
        val directory = Files.createDirectory(temp.resolve("runtime"))
        WindowsTelegramUnderlayRelay.Session(helper, directory, 12) {
            AutoCloseable { released.incrementAndGet() }
        }.use { session ->
            session.initialize()
            helper.commands.poll(2, TimeUnit.SECONDS)
            helper.emit(flow)
            assertEquals("ALLOW 99", helper.commands.poll(2, TimeUnit.SECONDS))
            helper.emit("CLOSED invalid")
            helper.emit("FLOW 100 12 ::1 50123 149.154.175.50 443")
            assertEquals("DENY 100", helper.commands.poll(2, TimeUnit.SECONDS))
            assertEquals(0, released.get())
            helper.emit("CLOSED 99")
            helper.emit("FLOW 101 12 0:0:0:0:0:0:0:1 50123 149.154.175.50 443")
            assertEquals("DENY 101", helper.commands.poll(2, TimeUnit.SECONDS))
            assertEquals(1, released.get())
        }
    }

    @Test
    fun `failed ALLOW write retries failed permit release when the control stream stops`() {
        val helper = FakeHelper(failAllow = true)
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val releases = AtomicInteger()
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) {
            AutoCloseable {
                if (releases.incrementAndGet() == 1) throw IOException("first release")
            }
        }
        session.initialize()
        helper.emit(flow)
        assertTrue(helper.stopped.await(2, TimeUnit.SECONDS))
        session.close()
        assertEquals(2, releases.get())
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `permit returned during shutdown is immediately released without sending ALLOW`() {
        val helper = FakeHelper()
        val pending = CountDownLatch(1)
        val releases = AtomicInteger()
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) {
            pending.countDown()
            check(helper.stopped.await(2, TimeUnit.SECONDS))
            AutoCloseable { releases.incrementAndGet() }
        }
        session.initialize()
        helper.commands.poll(2, TimeUnit.SECONDS)
        helper.emit(flow)
        assertTrue(pending.await(2, TimeUnit.SECONDS))
        session.close()
        assertEquals(1, releases.get())
        assertTrue(helper.commands.isEmpty())
    }

    @Test
    fun `unexpected three field readiness frame never enables a session`() {
        val helper = FakeHelper(readyKeyword = "OTHER")
        val directory = Files.createDirectory(temp.resolve("runtime"))
        val session = WindowsTelegramUnderlayRelay.Session(helper, directory, 12) { error("No permit expected") }
        val failure = assertThrows(ExecutionException::class.java) { session.initialize() }
        assertTrue(failure.cause?.message.orEmpty().contains("invalid readiness metadata"))
        session.close()
        assertFalse(helper.isAlive)
        assertFalse(Files.exists(directory))
    }

    private class ScriptedSocket(reply: ByteArray) : Socket() {
        private val input = reply.inputStream()
        private val output = ByteArrayOutputStream()
        var failClose = false
        var closeCount = 0
        var onReset: () -> Unit = {}

        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val target = endpoint as InetSocketAddress
            assertEquals("127.0.0.1", target.address.hostAddress)
            assertEquals(43210, target.port)
        }

        override fun getInputStream() = input
        override fun getOutputStream() = output
        override fun isClosed() = closeCount > 0
        override fun setSoTimeout(timeout: Int) {
            if (timeout == 0) onReset()
        }

        override fun close() {
            closeCount++
            if (failClose) throw IOException("socket close")
        }
    }

    private class FakeHelper(
        private val failClose: Boolean = false,
        private val failAllow: Boolean = false,
        private val destroyFailure: IOException? = null,
        private val readyKeyword: String = "READY",
    ) : Process() {
        val stopped = CountDownLatch(1)
        private val controlInput = PipedInputStream()
        private val controlOutput = PipedOutputStream(controlInput)
        private val commandBuffer = ByteArrayOutputStream()
        val commands = LinkedBlockingQueue<String>()
        private val alive = AtomicInteger(1)

        @Volatile
        var delayExit = false

        private val output = object : OutputStream() {
            override fun write(value: Int) {
                if (value == '\n'.code) {
                    val line = commandBuffer.toString(StandardCharsets.US_ASCII.name())
                    commandBuffer.reset()
                    if (failAllow && line.startsWith("ALLOW ")) throw IOException("write failed")
                    commands.offer(line)
                    if (line.startsWith("{")) {
                        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
                        controlOutput.write("$readyKeyword 43210 $token\n".toByteArray(StandardCharsets.US_ASCII))
                        controlOutput.flush()
                    }
                } else {
                    commandBuffer.write(value)
                }
            }

            override fun close() {
                if (alive.getAndSet(0) == 1) {
                    controlOutput.close()
                    stopped.countDown()
                    if (failClose) throw IOException("command close")
                }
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
            return !isAlive
        }
        override fun exitValue(): Int = if (alive.get() == 0) 0 else throw IllegalThreadStateException()
        override fun destroy() {
            output.close()
        }
        override fun destroyForcibly(): Process = this.also {
            output.close()
            destroyFailure?.let { throw it }
        }
        override fun isAlive(): Boolean = alive.get() == 1 || delayExit
    }
}
