package ru.ozero.commondns

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SocksDohResolverTest {
    @Test
    fun `SOCKS port must be a valid TCP port`() {
        assertInvalidPort(0)
        assertInvalidPort(65_536)
    }

    @Test
    fun `default resolver and dns adapter report a refused SOCKS destination`() = runTest {
        RefusingSocksServer().use { socks ->
            val resolver = SocksDohResolver(socks.port, timeoutMs = 1_000L)

            val result = resolver.asDnsResolver().resolve("example.com")

            assertIs<DohResult.Failure>(result)
            assertTrue(result.reason.isNotBlank())
            assertEquals(5, socks.replyCode.get())
        }
    }

    private fun assertInvalidPort(port: Int) {
        val error = runCatching { SocksDohResolver(port) }.exceptionOrNull()
        assertIs<IllegalArgumentException>(error)
        assertTrue(error.message.orEmpty().contains("socksPort"))
    }

    private class RefusingSocksServer : AutoCloseable {
        private val server = ServerSocket().apply {
            reuseAddress = true
            bind(java.net.InetSocketAddress("127.0.0.1", 0))
            soTimeout = 5_000
        }

        val port: Int get() = server.localPort
        val replyCode = AtomicInteger()
        private val worker = Thread(::handleClient, "test-socks5-server").apply { start() }

        private fun handleClient() {
            server.accept().use { socket ->
                socket.soTimeout = 5_000
                val input = DataInputStream(socket.getInputStream())
                val output = DataOutputStream(socket.getOutputStream())
                check(input.readUnsignedByte() == 5)
                val methodCount = input.readUnsignedByte()
                input.readNBytes(methodCount)
                output.write(byteArrayOf(5, 0))
                output.flush()

                check(input.readUnsignedByte() == 5)
                check(input.readUnsignedByte() == 1)
                input.readUnsignedByte()
                when (input.readUnsignedByte()) {
                    1 -> input.readNBytes(4)
                    3 -> input.readNBytes(input.readUnsignedByte())
                    4 -> input.readNBytes(16)
                    else -> error("unsupported SOCKS address type")
                }
                input.readUnsignedShort()
                replyCode.set(5)
                output.write(byteArrayOf(5, 5, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
            }
        }

        override fun close() {
            server.close()
            runCatching { worker.join(2_000) }
            check(!worker.isAlive) { "SOCKS test server did not stop" }
        }
    }
}
