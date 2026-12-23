package ru.ozero.desktop.engines.fptn

import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.fptn.FptnDesktopConnection.StartAttemptResult
import ru.ozero.desktop.vpn.core.DesktopVpnController.State

class FptnRunnerProtocolAndCleanupTest {
    @TempDir
    lateinit var root: Path

    private val child = Child()
    private val token = FptnDesktopToken(1, "user", "password", emptyList())
    private val server = FptnDesktopServer("test", "server.example", 443, "fingerprint", null)
    private val events = mutableListOf<String>()

    @Test
    fun `native event reader accepts only READY and ERROR without consuming subsequent lines`() {
        connection().use { connection ->
            val input = """{"event":"READY","mtu":1400}""" + "\r\n" + """{"event":"ERROR","code":502}"""
            val reader = input.reader().buffered()

            assertEquals(1400, connection.event(reader).getInt("mtu"))
            assertEquals(502, connection.event(reader).getInt("code"))
            assertNull(reader.readLine())
        }
    }

    @Test
    fun `native event reader distinguishes malformed truncated oversized and unexpected messages`() {
        connection().use { connection ->
            for ((input, expected) in listOf(
                "" to "closed its event stream",
                "broken" to "invalid event",
                "{}" to "unexpected event",
                """{"event":"ready"}""" to "unexpected event",
                "x".repeat(65_537) to "too large",
            )) {
                val failure = assertThrows(RuntimeException::class.java) {
                    connection.event(input.reader().buffered())
                }
                assertTrue(failure.message.orEmpty().contains(expected), failure.message)
                assertFalse(failure.message.orEmpty().contains("broken"))
            }
            val privateInput = "private native output"
            val malformed = assertThrows(IllegalStateException::class.java) {
                connection.event(privateInput.reader().buffered())
            }
            assertTrue(malformed.message.orEmpty().contains("${privateInput.length} characters"))
            assertFalse(malformed.message.orEmpty().contains(privateInput))
            child.alive = false
            for (input in listOf("", "bad\n", """{"event":"READY"}""" + "\n")) {
                val reader = input.byteInputStream().bufferedReader()
                val failure = assertThrows(IllegalStateException::class.java) { connection.event(reader) }
                assertTrue(failure.message.orEmpty().contains("exited before readiness"))
            }
        }
    }

    @Test
    fun `read timeout forces shutdown and distinguishes a stuck runner from a stopped one`() {
        connection().use { connection ->
            for (stops in listOf(false, true)) {
                child.stopAllowed = stops
                val timeout = TimeoutException("read")
                val input = object : BufferedReader("".reader()) {
                    override fun read(): Int = throw timeout
                }

                val failure = assertThrows(IllegalStateException::class.java) { connection.event(input) }

                assertSame(timeout, failure.cause)
                assertEquals(stops, failure.message.orEmpty().contains("readiness timed out"))
                assertEquals(!stops, child.isAlive)
            }
            assertEquals(2, child.forcedStops)
        }
    }

    @Test
    fun `event worker unwraps errors and preserves interruption of its waiting caller`() {
        assertThrows(IllegalArgumentException::class.java) { awaitFptnEvent(0, TimeUnit.SECONDS) { 1 } }
        val error = IOException("read failed")
        assertSame(
            error,
            assertThrows(IOException::class.java) {
                awaitFptnEvent<Unit>(1, TimeUnit.SECONDS) { throw error }
            },
        )
        val release = CountDownLatch(1)
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedException::class.java) {
                awaitFptnEvent(5, TimeUnit.SECONDS) { release.await() }
            }
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
            release.countDown()
        }
    }

    @Test
    fun `process stop timeout keeps routes and workspace until a later close succeeds`() {
        val received = PipedInputStream()
        val connection = connection(control = PipedOutputStream(received))
        try {
            assertEquals(
                StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            child.stopAllowed = false
            assertThrows(IllegalStateException::class.java) { connection.close() }
            assertEquals(State.FAILED, connection.snapshot().state)
            assertTrue(connection.snapshot().diagnosticFailure?.message.orEmpty().contains("did not stop cleanly"))
            assertTrue(Files.exists(root.resolve("session")))
            assertTrue(events.isEmpty())
            assertFalse(connection.markVerified())
            assertNull(connection.activeEgressTarget())
            assertFalse(connection.stopAndClose())
            assertTrue(child.isAlive)
            assertTrue(events.isEmpty())
            assertTrue(Files.isDirectory(root.resolve("session")))
            assertEquals(StartAttemptResult.NOT_STARTED, connection.connectAsync(token, server, "example.org").join())
        } finally {
            child.stopAllowed = true
            connection.close()
        }
        assertEquals(listOf("routes", "tun"), events)
        assertFalse(Files.exists(root.resolve("session")))
        assertNull(connection.snapshot().diagnosticFailure)
        assertNull(connection.snapshot().errorMessage)
        received.use {
            assertEquals(0, it.read())
            assertEquals(-1, it.read())
        }
    }

    @Test
    fun `missing exit status cleans verified runner and reports bounded diagnostic`() {
        connection().use { connection ->
            assertEquals(
                StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            assertTrue(connection.markVerified())
            assertNull(connection.activeEgressTarget())
            child.alive = false
            child.exit.completeExceptionally(IOException("private details"))

            awaitState(connection, State.STOPPED)

            val message = connection.snapshot().errorMessage.orEmpty()
            assertTrue(message.contains("exit status unavailable"))
            assertFalse(message.contains("private details"))
            assertEquals(listOf("routes", "tun"), events)
            assertEquals(0, child.control.size())
        }
    }

    @Test
    fun `unexpected exit retains failed cleanup until explicit close`() {
        var fail = true
        val connection = connection(onRouteClose = {
            if (fail) {
                fail = false
                error("busy")
            }
        })
        try {
            assertEquals(
                StartAttemptResult.ACTIVE,
                connection.connectAsync(token, server, "example.org").get(3, TimeUnit.SECONDS),
            )
            child.alive = false
            child.exit.complete(child)
            awaitState(connection, State.FAILED)
            assertEquals(listOf("routes"), events)
            assertTrue(Files.isDirectory(root.resolve("session")))
        } finally {
            connection.close()
        }
        assertEquals(listOf("routes", "routes", "tun"), events)
        assertFalse(Files.exists(root.resolve("session")))
    }

    @Test
    fun `failed interface inspection is tolerated before confirmed Linux TUN loss`() {
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Linux"))
        val probes = AtomicInteger()
        connection(exists = {
            if (probes.incrementAndGet() == 1) error("unavailable")
            false
        }).use { connection ->
            connection.connect(token, server, "example.org", bypassLan = true)
            awaitState(connection, State.ACTIVE_UNVERIFIED)
            assertTrue(connection.markVerified())
            awaitState(connection, State.STOPPED)
            assertTrue(probes.get() >= 2)
            assertTrue(connection.snapshot().errorMessage.orEmpty().contains("Исчез интерфейс TUN"))
            assertEquals(listOf("routes", "tun"), events)
        }
    }

    @Test
    fun `invalid synchronous SNI fails before admission and closed connection ignores valid requests`() {
        val connection = connection()
        try {
            assertThrows(IllegalArgumentException::class.java) { connection.connect(token, server, "not a domain") }
            assertEquals(State.STOPPED, connection.snapshot().state)
        } finally {
            connection.close()
        }
        connection.connect(token, server, "example.org")
        assertEquals(State.STOPPED, connection.snapshot().state)
        assertFalse(Files.exists(root.resolve("session")))
    }

    private fun FptnDesktopConnection.event(reader: BufferedReader): JSONObject {
        val method = javaClass.getDeclaredMethod("readEvent", BufferedReader::class.java, Process::class.java)
        method.isAccessible = true
        return try {
            method.invoke(this, reader, child) as JSONObject
        } catch (failure: InvocationTargetException) {
            throw failure.targetException
        }
    }

    private fun awaitState(connection: FptnDesktopConnection, expected: State) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val snapshot = connection.snapshot()
            if (snapshot.state == expected && !snapshot.operationPending) return
            TimeUnit.MILLISECONDS.sleep(5)
        }
        throw AssertionError("Expected $expected, got ${connection.snapshot()}")
    }

    private fun connection(
        exists: () -> Boolean = { true },
        control: OutputStream = child.control,
        onRouteClose: () -> Unit = {},
    ) =
        FptnDesktopConnection.forTesting(
            tunInterfaceExists = exists,
            runnerStarter = { _, _, _, _, _ ->
                FptnRunnerSession(
                    child,
                    "".reader().buffered(),
                    control,
                    AutoCloseable {
                        events += "routes"
                        onRouteClose()
                    },
                    AutoCloseable { events += "tun" },
                    Files.createDirectory(root.resolve("session")),
                    null,
                )
            },
        )

    private class Child : Process() {
        val control = ByteArrayOutputStream()
        val exit = CompletableFuture<Process>()

        @Volatile var alive = true

        @Volatile var stopAllowed = true

        override fun isAlive() = alive
        override fun getOutputStream() = control
        override fun getInputStream(): InputStream = InputStream.nullInputStream()
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = error("Unbounded wait")
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (stopAllowed) alive = false
            return !alive
        }
        override fun exitValue() = 9
        override fun onExit() = exit
        var forcedStops = 0
        override fun destroyForcibly(): Process {
            forcedStops++
            return this
        }
        override fun destroy() = error("Unexpected graceful destroy")
    }
}
