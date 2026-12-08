package ru.ozero.desktop.vpn.windows

import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.vpn.routing.WindowsRouteConfigurator

class WindowsWarpTelegramLiveWssTest {
    @Test
    fun `WARP tuple gate denies unmatched flow and completes live Telegram WSS handshake`() {
        assumeTrue(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val interfaceName = System.getenv(WARP_INTERFACE_ENV)?.takeIf(String::isNotBlank)
        assumeTrue(interfaceName != null, "A configured WARP adapter is required for the Windows live WSS gate")
        val configuredInterfaceName = requireNotNull(interfaceName)
        val endpoint = System.getenv(TELEGRAM_IP_ENV)?.takeIf(String::isNotBlank) ?: DEFAULT_TELEGRAM_IP
        val destination = TelegramDestination.resolve(endpoint, WSS_PORT)
            ?: throw AssertionError("The configured destination must be a known Telegram WSS IPv4 endpoint")
        val remote = InetAddress.getByName(endpoint) as? Inet4Address
            ?: throw AssertionError("The configured Telegram WSS endpoint must be numeric IPv4")
        val networkInterface = NetworkInterface.getNetworkInterfaces().toList()
            .singleOrNull { it.name == configuredInterfaceName || it.displayName == configuredInterfaceName }
            ?: throw AssertionError("The configured WARP adapter must exist")
        val local = networkInterface.inetAddresses.asSequence()
            .filterIsInstance<Inet4Address>()
            .filterNot { it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isMulticastAddress }
            .singleOrNull()
            ?: throw AssertionError("The configured WARP adapter must expose one usable IPv4 address")
        WindowsRouteConfigurator().verifyWarpTelegramRoute(configuredInterfaceName, endpoint)

        val unmatchedSocket = Socket()
        unmatchedSocket.bind(InetSocketAddress(local, 0))
        val mismatchedPort = if (unmatchedSocket.localPort == 65_535) 1 else unmatchedSocket.localPort + 1
        val mismatchLease = WindowsEgressGuard.installWarpTelegramFlowGateForTest(
            WindowsEgressGuard.WarpTelegramFlow(
                networkInterface.index,
                local.hostAddress,
                mismatchedPort,
                endpoint,
            ),
        )
        val mismatchFilterKeys = mismatchLease.filterKeys
        try {
            assertThrows(IOException::class.java) {
                unmatchedSocket.connect(InetSocketAddress(remote, WSS_PORT), SOCKET_TIMEOUT_MILLIS)
            }
        } finally {
            unmatchedSocket.close()
            mismatchLease.close()
        }
        mismatchFilterKeys.forEach { assertFalse(WindowsEgressGuard.testFilterExists(it)) }

        val socketFactory = WarpTestSocketFactory(local, networkInterface.index)
        val client = OkHttpClient.Builder()
            .socketFactory(socketFactory)
            .dns(Dns { listOf(remote) })
            .connectTimeout(SOCKET_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(SOCKET_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
            .build()
        val opened = CountDownLatch(1)
        val closed = CountDownLatch(1)
        var handshakeFailure: Throwable? = null
        val webSocket = client.newWebSocket(
            Request.Builder()
                .url("wss://${destination.host}/apiws")
                .header("Origin", "https://web.telegram.org")
                .header("Sec-WebSocket-Protocol", "binary")
                .build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    opened.countDown()
                }

                override fun onFailure(webSocket: WebSocket, failure: Throwable, response: Response?) {
                    handshakeFailure = failure
                    opened.countDown()
                    closed.countDown()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closed.countDown()
                }
            },
        )
        assertTrue(opened.await(SOCKET_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS))
        try {
            assertTrue(handshakeFailure == null, "Telegram WSS handshake failed: $handshakeFailure")
            assertTrue(webSocket.close(1000, "CI"))
            assertTrue(closed.await(SOCKET_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS))
        } finally {
            webSocket.cancel()
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
        val flowLease = socketFactory.takeLease()
        val flowFilterKeys = flowLease.filterKeys
        flowLease.close()
        flowFilterKeys.forEach { assertFalse(WindowsEgressGuard.testFilterExists(it)) }
        WindowsRouteConfigurator().verifyWarpTelegramRoute(configuredInterfaceName, endpoint)
    }

    private class WarpTestSocketFactory(
        private val localAddress: Inet4Address,
        private val interfaceIndex: Int,
    ) : SocketFactory() {
        private var connectedSocket: FlowSocket? = null

        override fun createSocket(): Socket = FlowSocket(localAddress, interfaceIndex).also { connectedSocket = it }

        override fun createSocket(host: String, port: Int): Socket = createSocket().apply {
            connect(InetSocketAddress(host, port), SOCKET_TIMEOUT_MILLIS)
        }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            createSocket().apply {
                bind(InetSocketAddress(localHost, localPort))
                connect(InetSocketAddress(host, port), SOCKET_TIMEOUT_MILLIS)
            }

        override fun createSocket(address: InetAddress, port: Int): Socket = createSocket().apply {
            connect(InetSocketAddress(address, port), SOCKET_TIMEOUT_MILLIS)
        }

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            createSocket().apply {
                bind(InetSocketAddress(localAddress, localPort))
                connect(InetSocketAddress(address, port), SOCKET_TIMEOUT_MILLIS)
            }

        fun takeLease(): WindowsEgressGuard.TestWfpLease =
            requireNotNull(connectedSocket?.lease) { "WARP WSS socket did not acquire its exact tuple filter lease" }

        private class FlowSocket(
            private val localAddress: Inet4Address,
            private val interfaceIndex: Int,
        ) : Socket() {
            var lease: WindowsEgressGuard.TestWfpLease? = null
                private set

            override fun connect(endpoint: SocketAddress, timeout: Int) {
                val target = endpoint as? InetSocketAddress
                    ?: throw IOException("WARP WSS socket requires a numeric internet destination")
                val remote = target.address as? Inet4Address
                if (target.isUnresolved || remote == null || target.port != WSS_PORT ||
                    TelegramDestination.resolve(remote.hostAddress, target.port) == null
                ) {
                    throw IOException("WARP WSS socket destination is outside the Telegram IPv4 allowlist")
                }
                bind(InetSocketAddress(localAddress, 0))
                lease = WindowsEgressGuard.installWarpTelegramFlowGateForTest(
                    WindowsEgressGuard.WarpTelegramFlow(
                        interfaceIndex,
                        localAddress.hostAddress,
                        localPort,
                        remote.hostAddress,
                    ),
                )
                try {
                    super.connect(target, timeout)
                } catch (failure: Throwable) {
                    runCatching { close() }.onFailure(failure::addSuppressed)
                    if (failure is IOException) throw failure
                    throw IOException("Could not connect through the exact WARP Telegram tuple gate", failure)
                }
            }

            override fun close() {
                var failure: Throwable? = null
                try {
                    super.close()
                } catch (closeFailure: Throwable) {
                    failure = closeFailure
                }
                try {
                    lease?.close()
                } catch (leaseFailure: Throwable) {
                    if (failure == null) failure = leaseFailure else failure.addSuppressed(leaseFailure)
                }
                if (failure != null) {
                    if (failure is IOException) throw failure
                    throw IOException("Could not close the WARP Telegram flow gate", failure)
                }
            }
        }
    }

    private companion object {
        const val WARP_INTERFACE_ENV = "OZERO_WINDOWS_WARP_INTERFACE"
        const val TELEGRAM_IP_ENV = "OZERO_WINDOWS_WARP_TELEGRAM_IP"
        const val DEFAULT_TELEGRAM_IP = "149.154.175.50"
        const val WSS_PORT = 443
        const val SOCKET_TIMEOUT_MILLIS = 8_000
    }
}
