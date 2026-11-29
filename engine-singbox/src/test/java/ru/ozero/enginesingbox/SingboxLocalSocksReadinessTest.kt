package ru.ozero.enginesingbox

import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingboxLocalSocksReadinessTest {

    private val readiness = SingboxLocalSocksReadiness()

    @Test
    fun `handshake negotiates SOCKS5 no-auth method`() = runTest {
        val request = AtomicReference<ByteArray?>()
        val listener = ServerSocket(0)
        val server = thread(isDaemon = true) {
            runCatching {
                listener.accept().use { socket ->
                    val input = socket.getInputStream()
                    request.set(ByteArray(3) { input.read().toByte() })
                    socket.getOutputStream().apply {
                        write(byteArrayOf(0x05, 0x00))
                        flush()
                    }
                }
            }
        }

        try {
            assertTrue(readiness.handshake(listener.localPort))
        } finally {
            listener.close()
            server.join(2_000)
        }

        assertContentEquals(byteArrayOf(0x05, 0x01, 0x00), requireNotNull(request.get()))
    }

    @Test
    fun `handshake rejects unsupported SOCKS version and authentication method`() = runTest {
        assertFalse(handshakeWithResponse(byteArrayOf(0x04, 0x00)))
        assertFalse(handshakeWithResponse(byteArrayOf(0x05, 0x02)))
    }

    @Test
    fun `handshake rejects nonpositive ports`() = runTest {
        assertFalse(readiness.handshake(0))
        assertFalse(readiness.handshake(-1))
    }

    private suspend fun handshakeWithResponse(response: ByteArray): Boolean {
        val listener = ServerSocket(0)
        val server = thread(isDaemon = true) {
            runCatching {
                listener.accept().use { socket ->
                    repeat(3) { socket.getInputStream().read() }
                    socket.getOutputStream().apply {
                        write(response)
                        flush()
                    }
                }
            }
        }

        return try {
            readiness.handshake(listener.localPort)
        } finally {
            listener.close()
            server.join(2_000)
        }
    }
}
