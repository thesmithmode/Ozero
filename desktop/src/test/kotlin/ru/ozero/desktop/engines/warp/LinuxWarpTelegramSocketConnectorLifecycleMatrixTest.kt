package ru.ozero.desktop.engines.warp

import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination

class LinuxWarpTelegramSocketConnectorLifecycleMatrixTest {
    @Test
    fun `all allowlisted Telegram addresses connect through their exact target and close only socket lease`() {
        val calls = mutableListOf<InetSocketAddress>()
        val created = mutableListOf<Socket>()
        var sessionCloseCalls = 0
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { target, _ ->
                calls += target
                Socket().also(created::add)
            },
            closeSession = { sessionCloseCalls++ },
        )

        TelegramDestination.underlayAddresses().forEach { ip ->
            val target = InetSocketAddress(InetAddress.getByName(ip), 443)
            val connection = connector.connect(target, 1_234)
            assertEquals(target, connection.target)
            assertSame(created.last(), connection.socket)
            connection.close()
            assertTrue(created.last().isClosed)
        }

        assertEquals(TelegramDestination.underlayAddresses().size, calls.size)
        assertEquals(TelegramDestination.underlayAddresses(), calls.map { it.address.hostAddress })
        assertEquals(0, sessionCloseCalls)
        connector.close()
        assertEquals(1, sessionCloseCalls)
    }

    @Test
    fun `rejects unresolved IPv6 neighboring and non WSS targets without connecting`() {
        var connects = 0
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { _, _ ->
                connects++
                Socket()
            },
            closeSession = {},
        )
        val rejected = listOf(
            InetSocketAddress.createUnresolved("149.154.175.50", 443),
            InetSocketAddress(InetAddress.getByName("149.154.175.49"), 443),
            InetSocketAddress(InetAddress.getByName("2001:db8::1"), 443),
            InetSocketAddress(InetAddress.getByName("149.154.175.50"), 80),
            InetSocketAddress(InetAddress.getByName("149.154.175.50"), 5222),
        )

        rejected.forEach { target ->
            assertThrows(IOException::class.java) { connector.connect(target, 500) }
        }
        assertEquals(0, connects)
    }

    @Test
    fun `connect racing route close closes its returned socket before failing`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val socket = Socket()
        var sessionCloseCalls = 0
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { _, _ ->
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
                socket
            },
            closeSession = { sessionCloseCalls++ },
        )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit<Throwable?> {
                runCatching {
                    connector.connect(InetSocketAddress("149.154.175.50", 443), 1_000)
                }.exceptionOrNull()
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))

            connector.close()
            release.countDown()

            assertTrue(result.get(2, TimeUnit.SECONDS) is IOException)
            assertTrue(socket.isClosed)
            assertEquals(1, sessionCloseCalls)
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `failed close permanently rejects new sockets and close retries until session cleanup succeeds`() {
        var closeCalls = 0
        var connects = 0
        val connector = LinuxWarpTelegramSocketConnector(
            connectSocket = { _, _ ->
                connects++
                Socket()
            },
            closeSession = {
                closeCalls++
                if (closeCalls == 1) throw IOException("retry route release")
            },
        )

        assertThrows(IOException::class.java) { connector.close() }
        assertThrows(IOException::class.java) {
            connector.connect(InetSocketAddress("149.154.175.50", 443), 1_000)
        }
        connector.close()
        connector.close()

        assertEquals(0, connects)
        assertEquals(2, closeCalls)
        assertThrows(IOException::class.java) {
            connector.connect(InetSocketAddress("149.154.175.50", 443), 1_000)
        }
    }
}
