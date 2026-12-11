package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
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

class WindowsTelegramUnderlayRelayControlAndSocketMatrixTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `flow parser denies malformed IDs endpoints and tuple fields without opening permits`() {
        val fixture = SessionFixture(temp)
        fixture.session.initialize()
        fixture.consumeInitializeRequest()
        val cases = listOf(
            "FLOW nope 12 192.168.10.20 50123 149.154.175.50 443" to "DENY nope",
            "FLOW 71 nope 192.168.10.20 50123 149.154.175.50 443" to "DENY 71",
            "FLOW 72 12 192.168.10.20 invalid 149.154.175.50 443" to "DENY 72",
            "FLOW 73 12 192.168.10.20 50123 149.154.175.50 invalid" to "DENY 73",
            "FLOW 74 12 192.168.10.20 50123 8.8.8.8 443" to "DENY 74",
            "FLOW 75 12 192.168.10.20 50123 149.154.175.50 80" to "DENY 75",
            "FLOW 76 12 192.168.10.20 65536 149.154.175.50 443" to "DENY 76",
            "FLOW 77 12 invalid-address 50123 149.154.175.50 443" to "DENY 77",
        )

        cases.forEach { (event, expectedCommand) ->
            fixture.helper.emit(event)
            assertEquals(expectedCommand, fixture.commands.poll(2, TimeUnit.SECONDS))
        }
        assertEquals(0, fixture.installed.get())
        fixture.session.close()
        assertFalse(Files.exists(fixture.runtimeDirectory))
    }

    @Test
    fun `duplicate flow ID with a different tuple releases only the rejected permit`() {
        val fixture = SessionFixture(temp)
        fixture.session.initialize()
        fixture.consumeInitializeRequest()

        fixture.helper.emit(flowEvent(id = 81, localPort = 50181))
        assertEquals("ALLOW 81", fixture.commands.poll(2, TimeUnit.SECONDS))
        fixture.helper.emit(flowEvent(id = 81, localPort = 50182))
        assertEquals("DENY 81", fixture.commands.poll(2, TimeUnit.SECONDS))

        assertEquals(2, fixture.installed.get())
        assertEquals(1, fixture.closed.get())
        fixture.session.close()
        assertEquals(2, fixture.closed.get())
        assertFalse(Files.exists(fixture.runtimeDirectory))
    }

    @Test
    fun `socket factory rejects non Telegram destinations local bindings and a closed relay`() {
        val fixture = SessionFixture(temp)
        fixture.session.initialize()
        fixture.consumeInitializeRequest()
        val factory = fixture.session.socketFactory()

        assertThrows(IOException::class.java) { factory.createSocket("8.8.8.8", 443) }
        assertThrows(IOException::class.java) { factory.createSocket("149.154.175.50", 80) }
        assertThrows(IOException::class.java) {
            factory.createSocket(
                "149.154.175.50",
                443,
                InetAddress.getByName("192.168.10.20"),
                50_000,
            )
        }

        fixture.session.close()
        assertThrows(IllegalStateException::class.java) { factory.createSocket("149.154.175.50", 443) }
    }

    @Test
    fun `loopback SOCKS handshake validates session and exact flow lease before returning socket`() {
        val token = ByteArray(32) { 9 }
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val runtimeDirectory = Files.createDirectory(temp.resolve("loopback-runtime-${System.nanoTime()}"))
            val helper = FakeControlHelper(readyFrame(server.localPort, token))
            val installedCount = AtomicInteger()
            val releaseCount = AtomicInteger()
            val session = WindowsTelegramUnderlayRelay.Session(
                helper,
                runtimeDirectory,
                interfaceIndex = INTERFACE_INDEX,
                installFlowPermit = { flow ->
                    installedCount.incrementAndGet()
                    assertEquals("192.168.10.20", flow.localAddress)
                    assertEquals(server.localPort, flow.localPort)
                    assertEquals("149.154.175.50", flow.remoteAddress)
                    assertEquals(443, flow.remotePort)
                    AutoCloseable { releaseCount.incrementAndGet() }
                },
            )
            session.initialize()
            assertTrue(helper.commands.poll(2, TimeUnit.SECONDS).orEmpty().startsWith("{"))

            val serverCompleted = CountDownLatch(1)
            val serverFailure = AtomicInteger()
            val serverThread = Thread {
                try {
                    server.accept().use { client ->
                        val input = DataInputStream(client.getInputStream())
                        val output = client.getOutputStream()
                        assertEquals(listOf(5, 1, 2), List(3) { input.readUnsignedByte() })
                        output.write(byteArrayOf(5, 2))
                        output.flush()

                        assertEquals(1, input.readUnsignedByte())
                        val userLength = input.readUnsignedByte()
                        val user = ByteArray(userLength)
                        input.readFully(user)
                        val tokenLength = input.readUnsignedByte()
                        val receivedToken = ByteArray(tokenLength)
                        input.readFully(receivedToken)
                        assertEquals("ozero-tgwss", String(user, Charsets.US_ASCII))
                        assertTrue(token.contentEquals(receivedToken))
                        output.write(byteArrayOf(1, 0))
                        output.flush()

                        val request = ByteArray(10)
                        input.readFully(request)
                        assertEquals(5, request[0].toInt() and 0xFF)
                        assertEquals(1, request[1].toInt() and 0xFF)
                        assertEquals(1, request[3].toInt() and 0xFF)
                        assertEquals("149.154.175.50", InetAddress.getByAddress(request.copyOfRange(4, 8)).hostAddress)
                        assertEquals(443, ((request[8].toInt() and 0xFF) shl 8) or (request[9].toInt() and 0xFF))

                        helper.emit(flowEvent(91, server.localPort))
                        assertEquals("ALLOW 91", helper.commands.poll(2, TimeUnit.SECONDS))
                        output.write(byteArrayOf(5, 0, 0, 1, 0xC0.toByte(), 0xA8.toByte(), 0x0A, 0x14))
                        output.write(byteArrayOf((server.localPort ushr 8).toByte(), server.localPort.toByte()))
                        output.flush()

                        val echo = input.readUnsignedByte()
                        output.write(echo)
                        output.flush()
                    }
                } catch (_: Throwable) {
                    serverFailure.incrementAndGet()
                } finally {
                    serverCompleted.countDown()
                }
            }.apply { isDaemon = true; start() }

            try {
                val socket = session.socketFactory().createSocket("149.154.175.50", 443)
                socket.use {
                    it.getOutputStream().write(0x5A)
                    assertEquals(0x5A, it.getInputStream().read())
                    assertTrue(it.isConnected)
                }
                assertTrue(serverCompleted.await(2, TimeUnit.SECONDS))
                assertEquals(0, serverFailure.get())
                assertEquals(1, releaseCount.get())
                assertEquals(1, installedCount.get())
            } finally {
                session.close()
            }
            assertEquals(1, releaseCount.get())
            assertFalse(Files.exists(runtimeDirectory))
        }
    }

    @Test
    fun `invalid readiness versions ports and credentials fail before publishing session state`() {
        val shortToken = Base64.getUrlEncoder().withoutPadding().encodeToString(byteArrayOf(1, 2, 3))
        val invalidFrames = listOf(
            "READY 43210",
            "READY 0 ${tokenText()}",
            "READY 70000 ${tokenText()}",
            "READY invalid ${tokenText()}",
            "READY 43210 !!!",
            "READY 43210 $shortToken",
        )

        invalidFrames.forEachIndexed { index, frame ->
            val runtime = Files.createDirectory(temp.resolve("invalid-runtime-$index"))
            val helper = FakeControlHelper(frame)
            val session = WindowsTelegramUnderlayRelay.Session(
                helper,
                runtime,
                interfaceIndex = INTERFACE_INDEX,
                installFlowPermit = { error("Readiness failure cannot install a flow permit") },
            )
            assertThrows(ExecutionException::class.java) { session.initialize() }
            session.close()
            assertFalse(Files.exists(runtime))
        }
    }

    private fun flowEvent(id: Long, localPort: Int) =
        "FLOW $id $INTERFACE_INDEX 192.168.10.20 $localPort 149.154.175.50 443"

    private fun SessionFixture(
        parent: Path,
        port: Int = 43_210,
        token: ByteArray = ByteArray(32) { 7 },
    ) = Fixture(
        runtimeDirectory = Files.createDirectory(parent.resolve("socket-runtime-${System.nanoTime()}")),
        helper = FakeControlHelper(readyFrame(port, token)),
    )

    private class Fixture(
        val runtimeDirectory: Path,
        val helper: FakeControlHelper,
    ) {
        val commands = helper.commands
        val installed = AtomicInteger()
        val closed = AtomicInteger()
        var session = WindowsTelegramUnderlayRelay.Session(
            helper,
            runtimeDirectory,
            interfaceIndex = INTERFACE_INDEX,
            installFlowPermit = { flow ->
                installed.incrementAndGet()
                assertEquals("149.154.175.50", flow.remoteAddress)
                AutoCloseable { closed.incrementAndGet() }
            },
        )

        fun consumeInitializeRequest() {
            assertTrue(commands.poll(2, TimeUnit.SECONDS).orEmpty().startsWith("{"))
        }
    }

    private class FakeControlHelper(private val ready: String) : Process() {
        private val controlInput = java.io.PipedInputStream()
        private val controlOutput = java.io.PipedOutputStream(controlInput)
        private val commandBuffer = ByteArrayOutputStream()
        val commands = LinkedBlockingQueue<String>()
        private val alive = AtomicInteger(1)

        private val output = object : OutputStream() {
            override fun write(value: Int) {
                if (value == '\n'.code) {
                    val line = commandBuffer.toString(Charsets.US_ASCII.name())
                    commandBuffer.reset()
                    commands.offer(line)
                    if (line.startsWith("{")) {
                        controlOutput.write((ready + "\n").toByteArray(Charsets.US_ASCII))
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
            controlOutput.write((line + "\n").toByteArray(Charsets.US_ASCII))
            controlOutput.flush()
        }

        override fun getOutputStream(): OutputStream = output
        override fun getInputStream(): InputStream = controlInput
        override fun getErrorStream(): InputStream = ByteArrayInputStream(byteArrayOf())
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

    private companion object {
        const val INTERFACE_INDEX = 12
        fun tokenText() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        fun readyFrame(port: Int, token: ByteArray = ByteArray(32) { 7 }) =
            "READY $port ${Base64.getUrlEncoder().withoutPadding().encodeToString(token)}"
    }
}
