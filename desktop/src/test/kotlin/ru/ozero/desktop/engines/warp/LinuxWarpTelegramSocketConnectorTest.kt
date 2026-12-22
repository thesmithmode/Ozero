package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LinuxWarpTelegramSocketConnectorTest {
    @Test
    fun `connect permits only allowlisted Telegram IPv4 WSS endpoints and connector owns route lease`() {
        val target = InetSocketAddress(InetAddress.getByName("149.154.175.50"), 443)
        val socket = Socket()
        val calls = mutableListOf<String>()
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { requested, timeout ->
                assertEquals(target, requested)
                assertEquals(2_000, timeout)
                calls += "connect"
                socket
            },
            closeSession = { calls += "stop-route-lease" },
        )

        val connection = connector.connect(target, 2_000)
        assertSame(socket, connection.socket)
        assertTrue(calls.contains("connect"))
        connection.close()
        assertTrue(socket.isClosed)
        assertTrue(calls.none { it == "stop-route-lease" })
        connector.close()
        connector.close()
        assertEquals(listOf("connect", "stop-route-lease"), calls)
    }

    @Test
    fun `connect rejects non Telegram and non WSS targets before opening a socket`() {
        val calls = mutableListOf<String>()
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { _, _ ->
                calls += "connect"
                Socket()
            },
            closeSession = { calls += "stop-route-lease" },
        )

        assertThrows(IOException::class.java) {
            connector.connect(InetSocketAddress(InetAddress.getByName("8.8.8.8"), 443), 1_000)
        }
        assertThrows(IOException::class.java) {
            connector.connect(InetSocketAddress(InetAddress.getByName("149.154.175.50"), 5222), 1_000)
        }
        assertThrows(IOException::class.java) {
            connector.connect(InetSocketAddress(InetAddress.getByName("1.1.1.1"), 80), 1_000)
        }
        assertEquals(emptyList<String>(), calls)
    }

    @Test
    fun `pinned DNS uses the scoped WARP connector`() {
        val target = InetSocketAddress(InetAddress.getByName("1.1.1.1"), 443)
        val socket = Socket()
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { requested, timeout ->
                assertEquals(target, requested)
                assertEquals(1_000, timeout)
                socket
            },
            closeSession = {},
        )

        connector.connect(target, 1_000).use { assertSame(socket, it.socket) }
        assertTrue(socket.isClosed)
        connector.close()
    }

    @Test
    fun `failed route lease close is retryable`() {
        var closeCalls = 0
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { _, _ -> Socket() },
            closeSession = {
                closeCalls++
                if (closeCalls == 1) throw IOException("route cleanup failed")
            },
        )

        assertThrows(IOException::class.java) { connector.close() }
        connector.close()
        connector.close()

        assertEquals(2, closeCalls)
    }
}
