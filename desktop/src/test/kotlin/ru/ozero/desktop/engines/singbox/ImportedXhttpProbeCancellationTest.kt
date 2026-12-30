package ru.ozero.desktop.engines.singbox

import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.core.SocksCredentials

internal class ImportedXhttpProbeCancellationTest {
    @Test
    fun `stop and deadline interrupt the probe worker`() {
        for (stop in listOf(true, false)) {
            val entered = CountDownLatch(1)
            val interrupted = CountDownLatch(1)
            val caller = Thread {
                runCatching {
                    runCancellableXhttpProbe(if (stop) 5_000 else 1_000) { _, _ ->
                        entered.countDown()
                        try {
                            CountDownLatch(1).await()
                        } catch (failure: InterruptedException) {
                            interrupted.countDown()
                            throw failure
                        }
                        true
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            if (stop) caller.interrupt()
            caller.join(3_000)
            assertFalse(caller.isAlive)
            assertTrue(interrupted.await(3, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `stop and deadline close stalled socks and tls connections`() {
        for (tls in listOf(false, true)) {
            for (stop in listOf(true, false)) {
                assertStalledConnectionClosed(tls, stop)
            }
        }
    }

    private fun assertStalledConnectionClosed(tls: Boolean, stop: Boolean) {
        StalledSocksFixture(tls).use { fixture ->
            val session = ProxyEngineSession(
                "127.0.0.1", fixture.port, socksCredentials = SocksCredentials("user", "password"),
            ) {}
            val success = AtomicBoolean(true)
            val caller = Thread {
                success.set(
                    runCatching {
                        probeRunningXhttpSession(session, if (stop) 5_000 else 1_000)
                    }.getOrDefault(false),
                )
            }.apply {
                isDaemon = true
                start()
            }
            assertTrue(fixture.entered.await(3, TimeUnit.SECONDS))
            if (stop) caller.interrupt()
            caller.join(3_000)
            assertFalse(caller.isAlive)
            assertFalse(success.get())
            assertTrue(fixture.disconnected.await(3, TimeUnit.SECONDS))
        }
    }
}

private class StalledSocksFixture(private val tls: Boolean) : AutoCloseable {
    private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5_000 }
    val port: Int get() = server.localPort
    val entered = CountDownLatch(1)
    val disconnected = CountDownLatch(1)
    private val worker = Thread {
        server.accept().close()
        server.accept().use { socket ->
            socket.soTimeout = 5_000
            val input = DataInputStream(socket.getInputStream())
            if (tls) negotiate(socket, input) else input.readUnsignedByte()
            entered.countDown()
            while (input.read() != -1) Unit
            disconnected.countDown()
        }
    }.apply {
        isDaemon = true
        start()
    }

    private fun negotiate(socket: Socket, input: DataInputStream) {
        val output = socket.getOutputStream()
        input.readNBytes(3)
        output.write(byteArrayOf(5, 2))
        input.readUnsignedByte()
        input.readNBytes(input.readUnsignedByte())
        input.readNBytes(input.readUnsignedByte())
        output.write(byteArrayOf(1, 0))
        input.readNBytes(3)
        when (input.readUnsignedByte()) {
            1 -> input.readNBytes(4)
            3 -> input.readNBytes(input.readUnsignedByte())
            4 -> input.readNBytes(16)
            else -> error("Unexpected address type")
        }
        input.readUnsignedShort()
        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0))
        output.flush()
        input.readUnsignedByte()
    }

    override fun close() {
        server.close()
        worker.join(3_000)
    }
}
