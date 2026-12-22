package ru.ozero.desktop.vpn.windows

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import java.io.IOException
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WindowsTelegramUnderlayLiveTest {
    @Test
    fun `WFP denies unleased Telegram TCP and allows only the live WebSocket tuple`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        assumeTrue(System.getenv("OZERO_WINDOWS_TGWSS_INTEGRATION") == "1")

        val host = "kws1.web.telegram.org"
        val remote = Dns.SYSTEM.lookup(host)
            .filterIsInstance<Inet4Address>()
            .firstOrNull { TelegramDestination.resolve(it.hostAddress, WSS_PORT) != null }
            ?: throw AssertionError("Telegram DNS returned no allowlisted IPv4 endpoint")
        val interfaceIndex = DatagramSocket().use { probe ->
            probe.connect(remote, WSS_PORT)
            NetworkInterface.getByInetAddress(probe.localAddress)?.index
                ?: throw AssertionError("Windows did not associate the physical route source with an interface")
        }
        val networkInterface = NetworkInterface.getByIndex(interfaceIndex)
            ?: throw AssertionError("The selected physical interface disappeared")
        assertTrue(networkInterface.isUp && !networkInterface.isLoopback && !networkInterface.isVirtual)
        assertTrue(networkInterface.hardwareAddress != null)

        val block = WindowsEgressGuard.installDifferentialBlockForTest(remote.hostAddress)
        val permitKeys = CopyOnWriteArrayList<String>()
        var session: WindowsTelegramUnderlayRelay.Session? = null
        var client: OkHttpClient? = null
        var webSocket: WebSocket? = null
        var blockClosed = false
        try {
            val relay = WindowsTelegramUnderlayRelay(
                currentUnderlayInterfaceIndex = { interfaceIndex },
                installFlowPermit = { flow ->
                    WindowsEgressGuard.permitUnderlayFlowForTest(flow).also { permitKeys += it.filterKey }
                },
            )
            Socket().use { unpermitted ->
                assertThrowsIo { unpermitted.connect(java.net.InetSocketAddress(remote, WSS_PORT), 3_000) }
            }

            session = relay.start()
            client = OkHttpClient.Builder()
                .socketFactory(session.socketFactory())
                .proxy(Proxy.NO_PROXY)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String): List<java.net.InetAddress> {
                            return if (hostname == host) listOf(remote) else Dns.SYSTEM.lookup(hostname)
                        }
                    },
                )
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .build()
            val opened = CountDownLatch(1)
            val closed = CountDownLatch(1)
            val status = AtomicInteger(-1)
            val negotiatedProtocol = java.util.concurrent.atomic.AtomicReference<String?>()
            val failed = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            webSocket = client.newWebSocket(
                Request.Builder()
                    .url("wss://$host/apiws")
                    .header("Origin", "https://web.telegram.org")
                    .header("Sec-WebSocket-Protocol", "binary")
                    .build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        status.set(response.code)
                        negotiatedProtocol.set(response.header("Sec-WebSocket-Protocol"))
                        opened.countDown()
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        closed.countDown()
                    }

                    override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                        failed.set(error)
                        opened.countDown()
                        closed.countDown()
                    }
                },
            )
            assertTrue(opened.await(25, TimeUnit.SECONDS), "Telegram WSS handshake did not finish")
            failed.get()?.let { throw AssertionError("Telegram WSS failed through its scoped WFP permit", it) }
            assertEquals(101, status.get())
            assertEquals("binary", negotiatedProtocol.get())
            assertTrue(permitKeys.isNotEmpty(), "Telegram WSS opened without a scoped WFP permit")
            assertTrue(webSocket.close(1000, null))
            assertTrue(closed.await(10, TimeUnit.SECONDS), "Telegram WSS socket did not close")
            failed.get()?.let { throw AssertionError("Telegram WSS failed while closing", it) }
        } finally {
            webSocket?.cancel()
            client?.dispatcher?.cancelAll()
            client?.connectionPool?.evictAll()
            client?.dispatcher?.executorService?.shutdownNow()
            try {
                session?.close()
            } finally {
                block.close()
                blockClosed = true
            }
        }
        assertTrue(blockClosed)
        assertFalse(WindowsEgressGuard.testFilterExists(block.filterKey), "temporary WFP block filter remained")
        permitKeys.forEach { key ->
            assertFalse(WindowsEgressGuard.testFilterExists(key), "temporary WFP flow permit remained")
        }
    }

    private fun assertThrowsIo(block: () -> Unit) {
        try {
            block()
        } catch (_: IOException) {
            return
        }
        throw AssertionError("An unleased TCP socket reached the Telegram endpoint")
    }

    private companion object {
        const val WSS_PORT = 443
    }
}
