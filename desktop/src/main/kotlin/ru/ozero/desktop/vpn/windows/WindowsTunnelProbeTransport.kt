package ru.ozero.desktop.vpn.windows

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketAddress
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import ru.ozero.desktop.engines.gfvpn.isPublicSourceAddress
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DnsMessage

/** Sends only the fixed probe's DNS and HTTPS over the captured interface address. */
internal class WindowsTunnelProbeTransport(
    private val paths: WindowsTunnelProbePath,
    private val allowPolicyFakeIp: Boolean,
) : WindowsTunnelProbeEnvironment {
    override fun capture() = paths.capture()
    override fun route(path: WindowsProbePath, address: InetAddress) = paths.route(path, address)

    override fun resolve(path: WindowsProbePath, host: String): InetAddress? {
        return firstWindowsDnsAnswer(path.dns.ipv4) { server ->
            resolveAt(path, host, InetAddress.getByName(server))
        }
    }

    private fun resolveAt(path: WindowsProbePath, host: String, resolver: InetAddress): InetAddress? {
        val id = SecureRandom().nextInt(65_536)
        val query = DnsMessage.query(host, DnsMessage.A_TYPE, id)
        return DatagramSocket(null).use { socket ->
            socket.bind(InetSocketAddress(path.source, 0))
            socket.soTimeout = 2_000
            socket.connect(InetSocketAddress(resolver, 53))
            check(socket.localAddress == path.source)
            socket.send(DatagramPacket(query, query.size))
            val reply = DatagramPacket(ByteArray(8_192), 8_192)
            socket.receive(reply)
            DnsMessage.addresses(reply.data.copyOf(reply.length), host, DnsMessage.A_TYPE, id)
                .firstOrNull { isAllowedWindowsProbeTarget(it, allowPolicyFakeIp) }
        }
    }

    override suspend fun request(
        path: WindowsProbePath,
        host: String,
        address: InetAddress,
        endpoint: String,
    ): LinuxPolicyProbeResult? {
        val sockets = BoundSockets(path.source, address)
        val pool = ConnectionPool(0, 1, TimeUnit.SECONDS)
        val client = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    if (hostname == host) listOf(address) else throw java.net.UnknownHostException()
            })
            .socketFactory(sockets)
            .proxy(Proxy.NO_PROXY)
            .connectionPool(pool)
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
        return try {
            val verifier = DesktopInternetVerifier(client, listOf(endpoint), 8_000, ::isPublicSourceAddress)
            val result = verifier.verify(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), "probe")
            result.takeIf { sockets.connected }
        } finally {
            pool.evictAll()
        }
    }
}

internal fun isAllowedWindowsProbeTarget(address: InetAddress, allowPolicyFakeIp: Boolean): Boolean {
    if (isPublicSourceAddress(address.hostAddress)) return true
    val bytes = address.address
    return allowPolicyFakeIp &&
        bytes.size == 4 &&
        (bytes[0].toInt() and 0xff) == 198 &&
        (bytes[1].toInt() and 0xff) in 18..19
}

private class BoundSockets(private val source: InetAddress, private val destination: InetAddress) : SocketFactory() {
    @Volatile var connected = false
        private set

    override fun createSocket(): Socket = object : Socket() {
        init {
            bind(InetSocketAddress(source, 0))
        }
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            val target = endpoint as? InetSocketAddress ?: error("Invalid probe socket destination")
            require(target.address == destination && target.port == 443)
            super.connect(target, timeout)
            check(localAddress == source && inetAddress == destination && port == 443)
            connected = true
        }
    }

    override fun createSocket(host: String, port: Int): Socket = createSocket().also {
        require(host == destination.hostAddress)
        it.connect(InetSocketAddress(destination, port))
    }
    override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int): Socket =
        throw UnsupportedOperationException("Unexpected probe socket operation")
    override fun createSocket(host: InetAddress, port: Int): Socket = createSocket().also {
        it.connect(InetSocketAddress(host, port))
    }
    override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int): Socket =
        throw UnsupportedOperationException("Unexpected probe socket operation")
}

/** Tries only the captured list, with each query bounded by its socket timeout. */
internal fun firstWindowsDnsAnswer(servers: List<String>, query: (String) -> InetAddress?): InetAddress? {
    for (server in servers) {
        val answer = runCatching { query(server) }.getOrNull()
        if (answer != null) return answer
    }
    return null
}
