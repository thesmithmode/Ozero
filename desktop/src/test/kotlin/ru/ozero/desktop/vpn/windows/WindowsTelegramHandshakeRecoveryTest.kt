package ru.ozero.desktop.vpn.windows

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.ozero.desktop.engines.tgwss.UnderlayHandshakeFixture
import ru.ozero.desktop.engines.tgwss.UnderlayHandshakeFixture.Phase

class WindowsTelegramHandshakeRecoveryTest {
    @TempDir lateinit var temp: Path

    private class Control(port: Int, token: ByteArray) : Process() {
        private val events = PipedInputStream()
        private val writer = PipedOutputStream(events)
        private val stopped = CountDownLatch(1)
        val allowed = CountDownLatch(1)
        private val commands = object : ByteArrayOutputStream() {
            override fun flush() {
                if (toString(Charsets.US_ASCII).endsWith("ALLOW 17\n")) allowed.countDown()
            }

            override fun close() {
                writer.close()
                stopped.countDown()
            }
        }

        init {
            val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(token)
            writer.write("READY $port $encoded\n".toByteArray())
            writer.flush()
        }

        fun announce() {
            writer.write("FLOW 17 12 192.168.10.20 50123 149.154.175.50 443\n".toByteArray())
            writer.flush()
            assertTrue(allowed.await(5, TimeUnit.SECONDS))
        }

        override fun getOutputStream() = commands
        override fun getInputStream() = events
        override fun getErrorStream() = ByteArray(1300).inputStream()
        override fun isAlive() = stopped.count > 0
        override fun waitFor(): Int {
            stopped.await()
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit) = stopped.await(timeout, unit)
        override fun exitValue() = if (isAlive) throw IllegalThreadStateException() else 0
        override fun destroy() = commands.close()
    }

    private val approved = byteArrayOf(5, 0, 0, 1, 192.toByte(), 168.toByte(), 10, 20, 195.toByte(), 203.toByte())

    private fun exchange(
        phase: Phase,
        reply: ByteArray,
        announce: Boolean = false,
        release: () -> Unit = {},
        client: (Socket, InetSocketAddress) -> Unit,
    ) {
        UnderlayHandshakeFixture().use { helper ->
            val control = Control(helper.port, helper.token)
            val runtime = Files.createTempDirectory(temp, "relay")
            val installed = AtomicInteger()
            val session = WindowsTelegramUnderlayRelay.Session(control, runtime, 12) {
                installed.incrementAndGet()
                AutoCloseable { release() }
            }
            session.use {
                session.initialize()
                if (announce) control.announce()
                helper.exchange(phase, reply) {
                    session.socketFactory().createSocket().use { socket ->
                        client(socket, InetSocketAddress(helper.endpoint, 443))
                    }
                }
            }
            assertEquals(if (announce) 1 else 0, installed.get())
            assertFalse(control.isAlive)
            assertFalse(Files.exists(runtime))
        }
    }

    @Test
    fun invalidNegotiationOrMissingExactFlowNeverPublishesAConnectedSocket() {
        val cases = listOf(
            Triple(Phase.GREETING, byteArrayOf(5, 0), "did not require credential authentication"),
            Triple(Phase.CREDENTIAL, byteArrayOf(1, 1), "rejected its session credential"),
            Triple(Phase.CONNECT, byteArrayOf(4, 0, 0, 1), "could not connect"),
            Triple(Phase.CONNECT, byteArrayOf(5, 2, 0, 1), "could not connect"),
            Triple(Phase.CONNECT, byteArrayOf(5, 0, 0, 4), "could not connect"),
            Triple(Phase.CONNECT, approved, "without an active exact WFP flow lease"),
        )
        cases.forEach { (phase, reply, message) ->
            exchange(phase, reply) { socket, destination ->
                val failure = assertThrows(IOException::class.java) { socket.connect(destination, 3000) }
                assertTrue(failure.message.orEmpty().contains(message), failure.toString())
                assertFalse(socket.isConnected)
                assertFalse(socket.isBound)
                assertNull(socket.remoteSocketAddress)
                assertThrows(IOException::class.java) { socket.getOutputStream() }
            }
        }
    }

    @Test
    fun mismatchedBoundPortCannotConsumeAnotherActiveLease() {
        val released = AtomicInteger()
        val other = approved.copyOf().apply { this[lastIndex] = 1 }
        exchange(Phase.CONNECT, other, announce = true, release = { released.incrementAndGet() }) { socket, address ->
            val failure = assertThrows(IOException::class.java) { socket.connect(address) }
            assertTrue(failure.message.orEmpty().contains("without an active exact WFP flow lease"))
            assertEquals(0, released.get())
        }
        assertEquals(1, released.get())
    }

    @Test
    fun boundSocketForwardsOptionsAndHalfCloseAndReleasesOnce() {
        val released = AtomicInteger()
        exchange(Phase.CONNECT, approved + 42.toByte(), true, { released.incrementAndGet() }) { socket, address ->
            socket.soTimeout = 3000
            socket.keepAlive = true
            socket.tcpNoDelay = true
            socket.connect(address, 12_000)
            assertTrue(socket.isBound)
            assertTrue(socket.isConnected)
            assertFalse(socket.isClosed)
            assertFalse(socket.isInputShutdown)
            assertFalse(socket.isOutputShutdown)
            assertTrue(socket.inetAddress.isLoopbackAddress)
            assertEquals(InetAddress.getByName("127.0.0.1"), socket.localAddress)
            assertEquals(InetSocketAddress(socket.localAddress, socket.localPort), socket.localSocketAddress)
            assertEquals(InetSocketAddress(socket.inetAddress, socket.port), socket.remoteSocketAddress)
            assertNull(socket.channel)
            assertEquals(3000, socket.soTimeout)
            assertTrue(socket.keepAlive)
            assertTrue(socket.tcpNoDelay)
            socket.keepAlive = false
            socket.tcpNoDelay = false
            assertFalse(socket.keepAlive)
            assertFalse(socket.tcpNoDelay)
            assertEquals(42, socket.getInputStream().read())
            socket.shutdownOutput()
            assertTrue(socket.isOutputShutdown)
            socket.shutdownInput()
            assertTrue(socket.isInputShutdown)
            assertEquals(0, released.get())
            socket.close()
            socket.close()
            assertTrue(socket.isClosed)
            assertEquals(1, released.get())
        }
        assertEquals(1, released.get())
    }

    @Test
    fun failedSocketReleaseSurfacesTheCauseAndShutdownRetriesTheOutstandingLease() {
        val attempts = AtomicInteger()
        val release = { if (attempts.incrementAndGet() == 1) throw IOException("temporary release failure") }
        exchange(Phase.CONNECT, approved, true, release) { socket, address ->
            socket.connect(address)
            val failure = assertThrows(IOException::class.java) { socket.close() }
            assertEquals("temporary release failure", failure.cause?.message)
            assertTrue(socket.isClosed)
            assertEquals(1, attempts.get())
        }
        assertEquals(2, attempts.get())
    }
}
