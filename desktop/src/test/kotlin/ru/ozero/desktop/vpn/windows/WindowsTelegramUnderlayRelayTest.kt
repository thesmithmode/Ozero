package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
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

    @Test
    fun `relay checks platform and packaged resource limits before helper launch`() {
        assertThrows(IllegalArgumentException::class.java) { relay(windows = false).start() }
        val invalid = listOf(
            null to "missing",
            byteArrayOf() to "empty",
            ByteArray(16 * 1024 + 1) to "size limit",
            "not JSON".toByteArray() to "manifest is invalid",
        )
        for ((bytes, reason) in invalid) {
            val failure = assertThrows(IOException::class.java) { relay(manifest = bytes).start() }
            assertTrue(failure.message.orEmpty().contains(reason))
        }
        val missing = assertThrows(IOException::class.java) { relay(binary = null).start() }
        assertTrue(missing.message.orEmpty().contains("missing"))
    }

    @Test
    fun `relay validates version source identity and binary digest before extraction`() {
        val invalid = listOf(
            manifest(version = 2) to "version",
            manifest(source = "0".repeat(64)) to "source identity",
            manifest(digest = "short") to "digest is invalid",
            manifest(digest = "0".repeat(64)) to "SHA-256 verification failed",
        )
        for ((bytes, reason) in invalid) {
            val failure = assertThrows(IllegalArgumentException::class.java) { relay(manifest = bytes).start() }
            assertTrue(failure.message.orEmpty().contains(reason))
        }
    }

    @Test
    fun `failed preparation launch and readiness each clean the extracted helper`() {
        lateinit var directory: Path
        val prepareFailure = assertThrows(IOException::class.java) {
            relay(prepare = {
                directory = it
                throw IOException("configuration failure")
            }).start()
        }
        assertEquals("configuration failure", prepareFailure.cause?.message)
        assertFalse(Files.exists(directory))
        val launchFailure = assertThrows(IOException::class.java) {
            relay { executable ->
                directory = executable.parent
                throw IOException("launch failure")
            }.start()
        }
        assertEquals("launch failure", launchFailure.cause?.message)
        assertFalse(Files.exists(directory))
        val helper = FakeHelper("READY 0 invalid-token")
        val readiness = assertThrows(ExecutionException::class.java) {
            relay { executable ->
                directory = executable.parent
                helper
            }.start()
        }
        assertTrue(readiness.cause is IOException)
        assertFalse(helper.isAlive)
        assertFalse(Files.exists(directory))
    }

    @Test
    fun `verified helper lives until relay close and receives the selected interface`() {
        val helper = FakeHelper()
        lateinit var binary: Path
        relay {
            binary = it
            helper
        }.start().use {
            assertEquals("ozero-tgwss-underlay.exe", binary.fileName.toString())
            assertEquals("fixture", Files.readString(binary))
            assertTrue(helper.isAlive)
            assertTrue(helper.commands.poll(2, TimeUnit.SECONDS)!!.contains("\"interfaceIndex\":12"))
        }
        assertFalse(helper.isAlive)
        assertFalse(Files.exists(binary.parent))
    }

    @Test
    fun `failed preparation preserves its cause when the extraction directory was already removed`() {
        val cause = IOException("preparation rejected")
        val failure = assertThrows(IOException::class.java) {
            relay(prepare = { directory ->
                Files.delete(directory)
                throw cause
            }).start()
        }
        assertSame(cause, failure.cause)
        assertTrue(cause.suppressed.isEmpty())
    }

    @Test
    fun `launch cleanup removes a replaced executable directory and preserves the deletion error`() {
        val cause = IOException("launch refused")
        lateinit var runtime: Path
        val failure = assertThrows(IOException::class.java) {
            relay { executable ->
                runtime = executable.parent
                Files.delete(executable)
                Files.createDirectory(executable)
                Files.createFile(executable.resolve("partial"))
                throw cause
            }.start()
        }
        assertSame(cause, failure.cause)
        assertTrue(cause.suppressed.single() is DirectoryNotEmptyException)
        assertFalse(Files.exists(runtime))
    }

    @Test
    fun `initialization failure retains abnormal helper exit as a cleanup failure`() {
        val helper = FakeHelper("INVALID", exitCode = 17)
        lateinit var runtime: Path
        val failure = assertThrows(ExecutionException::class.java) {
            relay { executable ->
                runtime = executable.parent
                helper
            }.start()
        }
        assertTrue(failure.cause is IOException)
        val cleanup = failure.suppressed.single()
        assertTrue(cleanup.cause?.message.orEmpty().contains("exited with status 17"))
        assertFalse(Files.exists(runtime))
        assertFalse(helper.isAlive)
    }

    private fun relay(
        windows: Boolean = true,
        manifest: ByteArray? = manifest(),
        binary: ByteArray? = "fixture".toByteArray(),
        prepare: (Path) -> Unit = {},
        launch: (Path) -> Process = { throw AssertionError("Unexpected launch") },
    ) = WindowsTelegramUnderlayRelay(
        currentUnderlayInterfaceIndex = { 12 },
        installFlowPermit = { throw AssertionError("Unexpected permit") },
        isWindowsHost = { windows },
        openResource = { path ->
            val bytes = if (path.endsWith(".json")) manifest else binary
            bytes?.inputStream()
        },
        prepareDirectory = prepare,
        startHelper = launch,
    )

    private fun manifest(
        version: Int = 1,
        source: String = "9b63c60090d424cb79672831f51169f9275e09f4627565305baef6959cdf32c6",
        digest: String = MessageDigest.getInstance("SHA-256").digest("fixture".toByteArray())
            .joinToString("") { "%02x".format(it) },
    ) = JSONObject()
        .put("version", version)
        .put("sourceSha256", source)
        .put("binarySha256", digest)
        .toString()
        .toByteArray()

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

    private class FakeHelper(
        private val readyFrame: String = defaultReadyFrame(),
        private val exitCode: Int = 0,
    ) : Process() {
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
            return exitCode
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            if (alive.get() == 0) return true
            output.close()
            return true
        }
        override fun exitValue(): Int = if (alive.get() == 0) exitCode else throw IllegalThreadStateException()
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
