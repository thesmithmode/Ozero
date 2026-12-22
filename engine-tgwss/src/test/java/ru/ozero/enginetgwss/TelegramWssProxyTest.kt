package ru.ozero.enginetgwss

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

class TelegramWssProxyTest {
    @Test
    fun `loopback listener rejects non Telegram destinations without network access`() {
        TelegramWssProxy { true }.use { proxy ->
            val port = proxy.start()
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 2000
                val output = socket.getOutputStream()
                val input = DataInputStream(socket.getInputStream())
                output.write(byteArrayOf(5, 1, 0, 5, 1, 0, 1, 127, 0, 0, 1, 1, 187.toByte()))
                output.flush()
                val response = ByteArray(12).also { input.readFully(it) }
                assertArrayEquals(byteArrayOf(5, 0, 5, 2, 0, 1, 0, 0, 0, 0, 0, 0), response)
                assertEquals(-1, input.read())
            }
            assertEquals(0L, proxy.bytesIn)
            assertEquals(0L, proxy.bytesOut)
        }
    }

    @Test
    fun `invalid ports do not consume the listener and duplicate startup leaves the existing listener intact`() {
        TelegramWssProxy(warpPort = 1080) { false }.use { proxy ->
            assertThrows(IllegalArgumentException::class.java) { proxy.start(-1) }
            assertThrows(IllegalArgumentException::class.java) { proxy.start(65536) }
            val port = proxy.start()
            assertThrows(IllegalStateException::class.java) { proxy.start() }
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 3000
                client.getOutputStream().write(byteArrayOf(5, 1, 2))
                val input = DataInputStream(client.getInputStream())
                assertArrayEquals(byteArrayOf(5, -1), ByteArray(2).also { input.readFully(it) })
                assertEquals(-1, input.read())
            }
        }
    }

    @Test
    fun `close releases listener and prevents restart`() {
        val proxy = TelegramWssProxy { true }
        try {
            val port = proxy.start()
            val field = TelegramWssProxy::class.java.getDeclaredField("listener").apply { isAccessible = true }
            val listener = field.get(proxy) as ServerSocket
            assertEquals(port, listener.localPort)
            assertTrue(listener.isBound)
            assertFalse(listener.isClosed)
            proxy.close()
            proxy.close()
            assertTrue(listener.isClosed)
            assertThrows(SocketException::class.java) { listener.accept() }
            assertThrows(IllegalStateException::class.java) { proxy.start() }
        } finally {
            proxy.close()
        }
    }
}
