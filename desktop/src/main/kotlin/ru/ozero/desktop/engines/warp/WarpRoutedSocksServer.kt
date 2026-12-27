package ru.ozero.desktop.engines.warp

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import org.json.JSONObject
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.vpn.routing.DnsOverHttpsUpstreamResolver
import ru.ozero.desktop.vpn.routing.UpstreamDnsCancellation

private const val MAX_SOCKS_CREDENTIAL_BYTES = 255

private fun secureHostnameResolver(ipv4Only: Boolean): WarpRoutedSocksServer.OwnedHostnameResolver {
    val resolver = DnsOverHttpsUpstreamResolver(ipv4Only = ipv4Only)
    val cancellation = UpstreamDnsCancellation()
    val dns = resolver.asOkHttpDns(ipv6Enabled = !ipv4Only, cancellation = cancellation)
    return WarpRoutedSocksServer.OwnedHostnameResolver(
        lookup = { host -> dns.lookup(host).toTypedArray() },
        closeOwner = {
            cancellation.cancel()
            resolver.close()
        },
    )
}

internal fun sameWarpSocksAddress(left: InetAddress, right: InetAddress): Boolean =
    normalizeWarpSocksAddress(left).address.contentEquals(normalizeWarpSocksAddress(right).address)

internal fun normalizeWarpSocksAddress(address: InetAddress): InetAddress {
    val bytes = address.address
    if (address !is Inet6Address || bytes.size != 16) return address
    for (index in 0 until 10) if (bytes[index] != 0.toByte()) return address
    if (bytes[10] != 0xff.toByte() || bytes[11] != 0xff.toByte()) return address
    return InetAddress.getByAddress(bytes.copyOfRange(12, 16))
}

internal data class WarpRoutedSocksEndpoint(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
) {
    init {
        require(host == LOOPBACK_HOST && port in 1..65_535)
        require(username.isNotBlank() && username.length <= MAX_SOCKS_CREDENTIAL_BYTES)
        require(password.isNotBlank() && password.length <= MAX_SOCKS_CREDENTIAL_BYTES)
    }

    fun applyToEngineConfig(configJson: String): String =
        JSONObject(configJson)
            .put(TELEGRAM_WARP_SOCKS_PORT, port)
            .put(TELEGRAM_WARP_SOCKS_USERNAME, username)
            .put(TELEGRAM_WARP_SOCKS_PASSWORD, password)
            .toString()

    override fun toString(): String = "WarpRoutedSocksEndpoint(<redacted>)"

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val TELEGRAM_WARP_SOCKS_PORT = "warpSocksPort"
        const val TELEGRAM_WARP_SOCKS_USERNAME = "warpSocksUsername"
        const val TELEGRAM_WARP_SOCKS_PASSWORD = "warpSocksPassword"
    }
}

internal class WarpRoutedSocksServer(
    private val routeActive: () -> Boolean,
    hostnameResolver: ((String) -> Array<InetAddress>)? = null,
    private val warpTargetSocketConnector: WarpTargetSocketConnector? = null,
    private val destinationAllowed: (InetAddress) -> Boolean = ::isPublicUnicast,
    private val ipv4Only: Boolean = false,
    private val createOwnedHostnameResolver: () -> OwnedHostnameResolver = { secureHostnameResolver(ipv4Only) },
    private val onConfirmedWarpTcp: () -> Unit = {},
) : Closeable {
    internal class OwnedHostnameResolver(
        val lookup: (String) -> Array<InetAddress>,
        private val closeOwner: () -> Unit,
    ) : AutoCloseable {
        override fun close() = closeOwner()
    }

    private val externalHostnameResolver = if (warpTargetSocketConnector?.supportsFullFallback == true) {
        warpTargetSocketConnector::resolveHostnameOverWarp
    } else {
        hostnameResolver
    }
    private val hostnameResolverLock = Any()
    private var ownedHostnameResolver: OwnedHostnameResolver? = null
    private val closed = AtomicBoolean(false)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val warpConnections = ConcurrentHashMap<Socket, WarpTargetSocketConnection>()
    private val datagrams = ConcurrentHashMap.newKeySet<DatagramSocket>()
    private val relayThreads = ConcurrentHashMap.newKeySet<Thread>()
    private val credentials = WarpRoutedSocksCredentials.create()
    private val connectorLifecycle = ReentrantReadWriteLock()
    private var targetConnectorClosed = warpTargetSocketConnector == null
    private val workers = ThreadPoolExecutor(
        0,
        MAX_CLIENTS,
        30,
        TimeUnit.SECONDS,
        SynchronousQueue(),
    )

    @Volatile
    private var listener: ServerSocket? = null

    @Volatile
    private var acceptor: Thread? = null

    fun start(): WarpRoutedSocksEndpoint = start(::ServerSocket)

    @Synchronized
    internal fun start(createListener: () -> ServerSocket): WarpRoutedSocksEndpoint {
        check(!closed.get()) { "WARP SOCKS server is closed" }
        listener?.let { return endpoint(it.localPort) }
        var server: ServerSocket? = null
        try {
            check(isRouteActive()) { "WARP route lease is not active" }
            val startedServer = createListener()
            server = startedServer
            startedServer.reuseAddress = false
            startedServer.soTimeout = ROUTE_POLL_TIMEOUT_MS
            startedServer.bind(InetSocketAddress(LOOPBACK, 0), MAX_CLIENTS)
            // An immediate accept failure can close the socket and invalidate its port.
            val boundEndpoint = endpoint(startedServer.localPort)
            listener = startedServer
            acceptor = Thread({ accept(startedServer) }, "ozero-warp-routed-socks").apply {
                isDaemon = true
                start()
            }
            return boundEndpoint
        } catch (failure: Throwable) {
            listener = null
            server?.let { runCatching { it.close() }.onFailure(failure::addSuppressed) }
            runCatching(::closeResources).onFailure(failure::addSuppressed)
            throw failure
        }
    }

    fun isClosed(): Boolean = closed.get()

    private fun endpoint(port: Int) = WarpRoutedSocksEndpoint(
        LOOPBACK_HOST,
        port,
        credentials.username,
        credentials.password,
    )

    private fun accept(server: ServerSocket) {
        try {
            while (!closed.get()) {
                if (!isRouteActive()) {
                    closeResources()
                    return
                }
                val client = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: IOException) {
                    if (!closed.get()) closeResources()
                    return
                }
                if (!client.inetAddress.isLoopbackAddress || !isRouteActive()) {
                    runCatching { client.close() }
                    if (!isRouteActive()) {
                        closeResources()
                        return
                    }
                    continue
                }
                clients += client
                if (closed.get()) {
                    release(client)
                    return
                }
                try {
                    workers.execute {
                        try {
                            serve(client)
                        } finally {
                            release(client)
                        }
                    }
                } catch (_: RuntimeException) {
                    release(client)
                }
            }
        } finally {
            if (!closed.get() && !isRouteActive()) closeResources()
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = HANDSHAKE_TIMEOUT_MS
        val input = DataInputStream(client.getInputStream())
        val output = client.getOutputStream()
        try {
            if (!isRouteActive() || input.readUnsignedByte() != SOCKS_VERSION) return
            val methodCount = input.readUnsignedByte()
            if (methodCount !in 1..MAX_AUTH_METHODS) return
            val methods = ByteArray(methodCount).also(input::readFully)
            val acceptsPasswordAuth = methods.any { it.toInt() == USERNAME_PASSWORD }
            output.write(
                byteArrayOf(
                    SOCKS_VERSION.toByte(),
                    if (acceptsPasswordAuth) USERNAME_PASSWORD.toByte() else NO_ACCEPTABLE.toByte(),
                )
            )
            output.flush()
            if (!acceptsPasswordAuth || !authenticate(input, output)) return
            val request = readRequest(input, output) ?: return
            if (!isRouteActive()) {
                reply(output, SOCKS_GENERAL_FAILURE)
                return
            }
            when (request.command) {
                SOCKS_CONNECT -> connect(client, input, output, request)
                SOCKS_UDP_ASSOCIATE -> {
                    // The scoped connector only routes TCP. A local UDP relay would bypass it.
                    when {
                        warpTargetSocketConnector == null -> udpAssociate(client, input, output, request)
                        warpTargetSocketConnector.supportsFullFallback -> {
                            scopedUdpAssociate(client, input, output, request)
                        }
                        else -> reply(output, SOCKS_COMMAND_UNSUPPORTED)
                    }
                }
                else -> reply(output, SOCKS_COMMAND_UNSUPPORTED)
            }
        } catch (_: IOException) {
            Unit
        }
    }

    private fun authenticate(input: DataInputStream, output: java.io.OutputStream): Boolean {
        if (input.readUnsignedByte() != AUTH_VERSION) return false
        val usernameLength = input.readUnsignedByte()
        if (usernameLength !in 1..MAX_SOCKS_CREDENTIAL_BYTES) return false
        val username = ByteArray(usernameLength)
        try {
            input.readFully(username)
            val passwordLength = input.readUnsignedByte()
            if (passwordLength !in 1..MAX_SOCKS_CREDENTIAL_BYTES) return false
            val password = ByteArray(passwordLength)
            try {
                input.readFully(password)
                return synchronized(credentials) {
                    val valid = !closed.get() && credentials.matches(username, password)
                    val accepted = valid && !closed.get()
                    output.write(
                        byteArrayOf(
                            AUTH_VERSION.toByte(),
                            if (accepted) AUTH_SUCCESS.toByte() else AUTH_FAILURE.toByte(),
                        )
                    )
                    output.flush()
                    accepted
                }
            } finally {
                password.fill(0)
            }
        } finally {
            username.fill(0)
        }
    }

    private fun connect(
        client: Socket,
        input: DataInputStream,
        output: java.io.OutputStream,
        request: SocksRequest,
    ) {
        if (warpTargetSocketConnector != null &&
            !warpTargetSocketConnector.supportsFullFallback &&
            request.address.first().toInt() == SOCKS_DOMAIN
        ) {
            // Scoped routes accept resolved addresses only.
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return
        }
        val destinations = resolve(request.host, request.port)
        var upstream: Socket? = null
        for (destination in destinations) {
            if (!isRouteActive()) break
            if (!destinationAllowed(destination.address)) continue
            var candidate: Socket? = null
            try {
                val scopedConnection = warpTargetSocketConnector?.let { connectScoped(it, destination) }
                val connectedSocket = scopedConnection?.socket ?: Socket()
                candidate = connectedSocket
                if (scopedConnection == null) connectedSocket.connect(destination, CONNECT_TIMEOUT_MS)
                clients += connectedSocket
                upstream = connectedSocket
                break
            } catch (failure: Exception) {
                DesktopApplicationExceptionLogging.recordCaught("WARP SOCKS", "Connect SOCKS upstream", failure)
                candidate?.let(::release)
            }
        }
        val connected = upstream
        if (connected == null || !isRouteActive()) {
            connected?.let(::release)
            reply(output, if (isRouteActive()) SOCKS_HOST_UNREACHABLE else SOCKS_GENERAL_FAILURE)
            return
        }
        try {
            connected.soTimeout = ROUTE_POLL_TIMEOUT_MS
            client.soTimeout = ROUTE_POLL_TIMEOUT_MS
            reply(output, SOCKS_OK)
            if (warpTargetSocketConnector != null) runCatching { onConfirmedWarpTcp() }
            val down = startTrackedThread("ozero-warp-socks-down") {
                try {
                    copy(connected, client)
                } finally {
                    if (warpTargetSocketConnector?.supportsFullFallback == true) {
                        runCatching { client.shutdownOutput() }
                    } else {
                        runCatching { client.close() }
                        runCatching { connected.close() }
                    }
                }
            }
            copy(client, connected, input)
            runCatching { connected.shutdownOutput() }
            if (!awaitThread(down)) throw IOException("WARP SOCKS TCP relay did not stop")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            release(connected)
            runCatching { client.close() }
        }
    }

    private fun connectScoped(
        connector: WarpTargetSocketConnector,
        destination: InetSocketAddress,
    ): WarpTargetSocketConnection = connectorLifecycle.read {
        if (closed.get()) throw IOException("WARP target route is closed")
        val connection = connector.connect(destination, CONNECT_TIMEOUT_MS)
        warpConnections[connection.socket] = connection
        clients += connection.socket
        connection
    }

    private fun copy(source: Socket, destination: Socket, stream: java.io.InputStream? = null) {
        val input = stream ?: runCatching { source.getInputStream() }.getOrNull() ?: return
        val output = runCatching { destination.getOutputStream() }.getOrNull() ?: return
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        try {
            while (isRouteActive()) {
                val count = try {
                    input.read(buffer)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (count < 0 || !isRouteActive()) break
                output.write(buffer, 0, count)
                output.flush()
            }
        } catch (_: IOException) {
            Unit
        } finally {
            if (!isRouteActive()) {
                runCatching { source.close() }
                runCatching { destination.close() }
            }
        }
    }

    private fun validUdpClientRequest(client: Socket, request: SocksRequest): Boolean {
        if (request.port == 0) return true
        if (!isIpLiteral(request.host)) return false
        val address = runCatching { InetAddress.getByName(request.host) }.getOrNull() ?: return false
        return address.isAnyLocalAddress || sameWarpSocksAddress(address, client.inetAddress)
    }

    private fun scopedUdpAssociate(
        client: Socket,
        input: DataInputStream,
        output: java.io.OutputStream,
        request: SocksRequest,
    ) {
        if (!validUdpClientRequest(client, request)) {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return
        }
        relayScopedWarpUdpAssociation(client, input, request.port, scopedUdpOwner)
    }

    private val scopedUdpOwner = object : ScopedWarpUdpOwner {
        override fun isActive() = isRouteActive()
        override fun trackLocal(socket: DatagramSocket) {
            datagrams += socket
        }
        override fun releaseLocal(socket: DatagramSocket) = release(socket)
        override fun releaseRemote(association: WarpScopedDatagramAssociation) = release(association.controlSocket)
        override fun decode(frame: ByteArray) = decodeUdpRequest(frame)
        override fun resolve(host: String, port: Int) = this@WarpRoutedSocksServer.resolve(host, port)
        override fun watch(name: String, action: () -> Unit) {
            startTrackedThread(name, action)
        }

        override fun acquire(): WarpScopedDatagramAssociation = connectorLifecycle.read {
            check(isRouteActive()) { "WARP target route is closed" }
            val association = checkNotNull(warpTargetSocketConnector).openUdpAssociation()
            try {
                val control = association.controlSocket
                warpConnections[control] = WarpTargetSocketConnection(
                    control.remoteSocketAddress as InetSocketAddress, control, association,
                )
                clients += control
                association
            } catch (failure: Throwable) {
                runCatching(association::close).onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }

    private fun udpAssociate(
        client: Socket,
        input: DataInputStream,
        output: java.io.OutputStream,
        request: SocksRequest,
    ) {
        if (!validUdpClientRequest(client, request)) {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return
        }
        val relay = DatagramSocket(null)
        var watcher: Thread? = null
        try {
            relay.reuseAddress = false
            relay.bind(InetSocketAddress(LOOPBACK, 0))
            relay.soTimeout = ROUTE_POLL_TIMEOUT_MS
            datagrams += relay
            if (!isRouteActive()) {
                reply(output, SOCKS_GENERAL_FAILURE)
                return
            }
            output.write(
                byteArrayOf(
                    SOCKS_VERSION.toByte(), SOCKS_OK.toByte(), 0, SOCKS_IPV4.toByte(),
                    127, 0, 0, 1, (relay.localPort shr 8).toByte(), relay.localPort.toByte(),
                ),
            )
            output.flush()

            val controlClosed = AtomicBoolean(false)
            watcher = startTrackedThread("ozero-warp-socks-udp-control") {
                try {
                    input.read()
                } catch (_: IOException) {
                    Unit
                } finally {
                    controlClosed.set(true)
                }
            }
            receiveUdp(client, relay, controlClosed, request)
        } finally {
            // Also release the socket when bind, the SOCKS reply or watcher startup fails.
            release(relay)
            runCatching { client.close() }
            try {
                watcher?.join(CLOSE_WAIT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun receiveUdp(
        client: Socket,
        relay: DatagramSocket,
        controlClosed: AtomicBoolean,
        request: SocksRequest,
    ) {
        var clientEndpoint: SocketAddress? = null
        val remoteMappings = WarpUdpMappings(MAX_UDP_DESTINATIONS)
        // Reuse the packet buffer even while the association is idle. DatagramSocket
        // mutates the packet length after receive, so restore capacity for every packet.
        val data = ByteArray(MAX_UDP_PACKET_BYTES)
        val packet = DatagramPacket(data, data.size)
        while (isRouteActive() && !client.isClosed && !controlClosed.get()) {
            try {
                packet.length = data.size
                relay.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: IOException) {
                return
            }
            val sourceAddress = normalizeWarpSocksAddress(packet.address)
            val source = InetSocketAddress(sourceAddress, packet.port)
            if (clientEndpoint == null || source == clientEndpoint) {
                if (!sourceAddress.isLoopbackAddress ||
                    !sameWarpSocksAddress(sourceAddress, client.inetAddress)
                ) {
                    continue
                }
                val frame = packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val decoded = decodeUdpRequest(frame) ?: continue
                if (clientEndpoint == null) {
                    if (request.port != 0 && packet.port != request.port) continue
                    clientEndpoint = source
                }
                // The advertised relay socket is IPv4 loopback; reject IPv6 UDP targets until an
                // IPv6 relay socket can be advertised and observed on both desktop platforms.
                val targets = resolve(decoded.host, decoded.port).filter { it.address is Inet4Address }
                for (target in targets) {
                    if (!isRouteActive()) break
                    try {
                        relay.send(DatagramPacket(decoded.payload, decoded.payload.size, target))
                        remoteMappings.record(
                            target,
                            decoded.encodedAddress + byteArrayOf((target.port shr 8).toByte(), target.port.toByte()),
                        )
                        break // One datagram, one destination; do not fan out on a successful send.
                    } catch (_: IOException) {
                        Unit
                    }
                }
            } else {
                val encodedAddress = remoteMappings.replyAddress(source) ?: continue
                if (!isRouteActive()) return
                val frame = byteArrayOf(0, 0, 0) + encodedAddress +
                    packet.data.copyOfRange(packet.offset, packet.offset + packet.length)
                val destination = clientEndpoint ?: continue
                try {
                    relay.send(DatagramPacket(frame, frame.size, destination))
                } catch (_: IOException) {
                    return
                }
            }
        }
    }

    private fun readRequest(input: DataInputStream, output: java.io.OutputStream): SocksRequest? {
        if (input.readUnsignedByte() != SOCKS_VERSION) return null
        val command = input.readUnsignedByte()
        if (input.readUnsignedByte() != 0) return null
        val type = input.readUnsignedByte()
        if (command != SOCKS_CONNECT && command != SOCKS_UDP_ASSOCIATE) {
            reply(output, SOCKS_COMMAND_UNSUPPORTED)
            return null
        }
        val address = readAddress(input, type) ?: run {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return null
        }
        val port = input.readUnsignedShort()
        if (port == 0 && command == SOCKS_CONNECT) {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return null
        }
        return SocksRequest(command, address.first, port, address.second)
    }

    private fun readAddress(input: DataInputStream, type: Int): Pair<String, ByteArray>? {
        return when (type) {
            SOCKS_IPV4, SOCKS_IPV6 -> {
                val bytes = ByteArray(if (type == SOCKS_IPV4) 4 else 16).also(input::readFully)
                InetAddress.getByAddress(bytes).hostAddress to (byteArrayOf(type.toByte()) + bytes)
            }
            SOCKS_DOMAIN -> {
                val size = input.readUnsignedByte()
                if (size !in 1..MAX_DOMAIN_BYTES) return null
                val bytes = ByteArray(size).also(input::readFully)
                val host = bytes.toString(Charsets.US_ASCII)
                if (!isValidHost(host)) return null
                host.lowercase() to (byteArrayOf(type.toByte(), size.toByte()) + bytes)
            }
            else -> null
        }
    }

    private fun decodeUdpRequest(frame: ByteArray): WarpSocksUdpRequest? {
        // A one-byte domain needs only eight header bytes, less than an IPv4 destination.
        if (frame.size < UDP_HEADER_MIN_BYTES ||
            frame[0] != 0.toByte() ||
            frame[1] != 0.toByte() ||
            frame[2] != 0.toByte()
        ) {
            return null
        }
        val input = DataInputStream(frame.inputStream(3, frame.size - 3))
        return try {
            val (host, encodedAddress) = readAddress(input, input.readUnsignedByte()) ?: return null
            val port = input.readUnsignedShort()
            if (port == 0) return null
            WarpSocksUdpRequest(
                host, port, encodedAddress, frame.copyOfRange(frame.size - input.available(), frame.size),
            )
        } catch (_: java.io.EOFException) {
            null
        }
    }

    private fun resolve(host: String, port: Int): List<InetSocketAddress> {
        if (!isRouteActive()) return emptyList()
        return try {
            val addresses = if (isIpLiteral(host)) {
                listOf(InetAddress.getByName(host))
            } else {
                resolveHostname(host).toList()
            }
            addresses.filter { (!ipv4Only || it is Inet4Address) && destinationAllowed(it) }
                .map { InetSocketAddress(it, port) }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("WARP SOCKS", "Resolve SOCKS destination", failure)
            emptyList()
        }
    }

    private fun resolveHostname(host: String): Array<InetAddress> {
        externalHostnameResolver?.let { return it(host) }
        val resolver = synchronized(hostnameResolverLock) {
            check(!closed.get()) { "WARP SOCKS DNS is closed" }
            ownedHostnameResolver ?: createOwnedHostnameResolver().also { ownedHostnameResolver = it }
        }
        return resolver.lookup(host)
    }

    private fun closeOwnedHostnameResolver() = synchronized(hostnameResolverLock) {
        ownedHostnameResolver?.close()
        ownedHostnameResolver = null
    }

    private fun reply(output: java.io.OutputStream, status: Int) {
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), status.toByte(), 0, SOCKS_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    private fun release(socket: Socket) {
        val scopedConnection = warpConnections[socket]
        if (scopedConnection == null) {
            clients.remove(socket)
            runCatching { socket.close() }
            return
        }
        if (runCatching(scopedConnection::close).isSuccess) {
            warpConnections.remove(socket, scopedConnection)
            clients.remove(socket)
        }
    }

    private fun release(socket: DatagramSocket) {
        datagrams.remove(socket)
        runCatching { socket.close() }
    }

    private fun isRouteActive(): Boolean = !closed.get() && runCatching(routeActive).getOrDefault(false)

    private fun closeResources(retryFailedTargetConnector: Boolean = false, pendingWaitMs: Long = 0) {
        val shouldClose = synchronized(credentials) {
            if (!closed.compareAndSet(false, true)) {
                false
            } else {
                credentials.wipe()
                true
            }
        }
        if (shouldClose) {
            runCatching { listener?.close() }
            datagrams.forEach(::release)
            workers.shutdownNow()
        }
        clients.forEach(::release)
        // Cancel in-flight DNS and refuse any late allocation before releasing its route.
        // A failed owned resolver retirement is retried by explicit close().
        if (shouldClose || retryFailedTargetConnector) closeOwnedHostnameResolver()
        closeTargetConnector(shouldClose || retryFailedTargetConnector, pendingWaitMs)
    }

    private fun closeTargetConnector(requested: Boolean, pendingWaitMs: Long) {
        // A new child is registered under the read lock. Never drop the parent before a
        // late child is visible, but give an ordinary in-flight connect time to unwind.
        val writer = connectorLifecycle.writeLock()
        val acquired = try {
            // An interrupted caller can still release an uncontended route before joining its workers.
            writer.tryLock() || (pendingWaitMs > 0 && writer.tryLock(pendingWaitMs, TimeUnit.MILLISECONDS))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("WARP target route cleanup was interrupted", interrupted)
        }
        if (!acquired) throw IOException("WARP target route has pending connections")
        try {
            clients.forEach(::release)
            if (warpTargetSocketConnector != null && warpConnections.isNotEmpty()) {
                throw IOException("WARP target route cannot stop while its child sockets remain open")
            }
            if (!targetConnectorClosed && requested) {
                warpTargetSocketConnector?.close()
                targetConnectorClosed = true
            }
        } finally {
            writer.unlock()
        }
    }

    override fun close() = close(CLOSE_WAIT_MS)

    @Synchronized
    internal fun close(waitMillis: Long) {
        require(waitMillis > 0) { "A bounded shutdown wait is required" }
        closeResources(retryFailedTargetConnector = true, pendingWaitMs = waitMillis)
        if (!awaitThread(acceptor, waitMillis)) throw IOException("WARP SOCKS accept loop did not stop")
        if (!workers.awaitTermination(waitMillis, TimeUnit.MILLISECONDS)) {
            throw IOException("WARP SOCKS connections did not stop")
        }
        relayThreads.forEach { thread ->
            if (!awaitThread(thread, waitMillis)) throw IOException("WARP SOCKS relay thread did not stop")
        }
    }

    private fun startTrackedThread(name: String, action: () -> Unit): Thread {
        return Thread({
            try {
                action()
            } finally {
                relayThreads.remove(Thread.currentThread())
            }
        }, name).apply {
            isDaemon = true
            relayThreads += this
            start()
        }
    }

    private fun awaitThread(thread: Thread?, waitMillis: Long = CLOSE_WAIT_MS): Boolean {
        if (thread == null || thread === Thread.currentThread()) return true
        return try {
            thread.join(waitMillis)
            !thread.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private data class SocksRequest(val command: Int, val host: String, val port: Int, val address: ByteArray)

    private fun isIpLiteral(value: String): Boolean = value.all { it.isDigit() || it == '.' } || ':' in value

    private fun isValidHost(value: String): Boolean =
        value.split('.').all { label ->
            label.length in 1..63 &&
                label.first().isLetterOrDigit() &&
                label.last().isLetterOrDigit() &&
                label.all { it.isLetterOrDigit() || it == '-' }
        }

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val SOCKS_VERSION = 5
        private const val USERNAME_PASSWORD = 2
        private const val AUTH_VERSION = 1
        private const val AUTH_SUCCESS = 0
        private const val AUTH_FAILURE = 1
        private const val NO_ACCEPTABLE = 0xff
        private const val SOCKS_CONNECT = 1
        private const val SOCKS_UDP_ASSOCIATE = 3
        private const val SOCKS_IPV4 = 1
        private const val SOCKS_DOMAIN = 3
        private const val SOCKS_IPV6 = 4
        private const val SOCKS_OK = 0
        private const val SOCKS_GENERAL_FAILURE = 1
        private const val SOCKS_COMMAND_UNSUPPORTED = 7
        private const val SOCKS_ADDRESS_UNSUPPORTED = 8
        private const val SOCKS_HOST_UNREACHABLE = 4
        private const val MAX_AUTH_METHODS = 32
        private const val MAX_CLIENTS = 64
        private const val MAX_UDP_DESTINATIONS = 256
        private const val MAX_DOMAIN_BYTES = 253
        private const val MAX_UDP_PACKET_BYTES = 65_507
        private const val UDP_HEADER_MIN_BYTES = 8
        private const val COPY_BUFFER_SIZE = 16 * 1024
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val ROUTE_POLL_TIMEOUT_MS = 500
        private const val CLOSE_WAIT_MS = 5_000L

        private val BLOCKED_IPV4_NETWORKS = listOf(
            byteArrayOf(0, 0, 0, 0) to 8,
            byteArrayOf(10, 0, 0, 0) to 8,
            byteArrayOf(100, 64, 0, 0) to 10,
            byteArrayOf(127, 0, 0, 0) to 8,
            byteArrayOf(169.toByte(), 254.toByte(), 0, 0) to 16,
            byteArrayOf(172.toByte(), 16, 0, 0) to 12,
            byteArrayOf(192.toByte(), 0, 0, 0) to 24,
            byteArrayOf(192.toByte(), 0, 2, 0) to 24,
            byteArrayOf(192.toByte(), 88.toByte(), 99, 0) to 24,
            byteArrayOf(192.toByte(), 168.toByte(), 0, 0) to 16,
            byteArrayOf(198.toByte(), 18, 0, 0) to 15,
            byteArrayOf(198.toByte(), 51, 100, 0) to 24,
            byteArrayOf(203.toByte(), 0, 113, 0) to 24,
            byteArrayOf(224.toByte(), 0, 0, 0) to 4,
            byteArrayOf(240.toByte(), 0, 0, 0) to 4,
        )

        private fun isPublicUnicast(address: InetAddress): Boolean = when (address) {
            is Inet4Address -> {
                val bytes = address.address
                !address.isAnyLocalAddress &&
                    !address.isLoopbackAddress &&
                    !address.isLinkLocalAddress &&
                    !address.isSiteLocalAddress &&
                    BLOCKED_IPV4_NETWORKS.none { (network, prefix) -> matches(bytes, network, prefix) }
            }
            // Only 2000::/3 enters the IPv6 tunnel. This prefix excludes unspecified,
            // loopback, link-local, site-local and multicast addresses.
            is Inet6Address -> (address.address[0].toInt() and 0xe0) == 0x20
            else -> false
        }

        private fun matches(address: ByteArray, network: ByteArray, prefixBits: Int): Boolean {
            if (address.size != network.size) return false
            val fullBytes = prefixBits / Byte.SIZE_BITS
            val remainingBits = prefixBits % Byte.SIZE_BITS
            for (index in 0 until fullBytes) if (address[index] != network[index]) return false
            if (remainingBits == 0) return true
            val mask = (0xff shl (Byte.SIZE_BITS - remainingBits)) and 0xff
            return (address[fullBytes].toInt() and mask) == (network[fullBytes].toInt() and mask)
        }
    }
}

/**
 * Retains mutable verifier bytes only for the server lifetime. Endpoint/config values are immutable String
 * copies needed by the client; they cannot be zeroed and must not be logged or retained after teardown.
 */
internal class WarpRoutedSocksCredentials private constructor(
    username: String,
    password: String,
    private val usernameBytes: ByteArray,
    private val passwordBytes: ByteArray,
) {
    /** Strings are immutable; wipe verifier buffers and drop this holder's String references on teardown. */
    @Volatile
    var username: String = username
        private set

    @Volatile
    var password: String = password
        private set

    private var wiped = false

    @Synchronized
    fun matches(candidateUsername: ByteArray, candidatePassword: ByteArray): Boolean {
        val usernameMatches = MessageDigest.isEqual(candidateUsername, usernameBytes)
        val passwordMatches = MessageDigest.isEqual(candidatePassword, passwordBytes)
        return !wiped && usernameMatches && passwordMatches
    }

    @Synchronized
    fun wipe() {
        if (wiped) return
        usernameBytes.fill(0)
        passwordBytes.fill(0)
        username = ""
        password = ""
        wiped = true
    }

    companion object {
        fun create(): WarpRoutedSocksCredentials {
            val random = SecureRandom()
            fun token(): String {
                val bytes = ByteArray(32).also(random::nextBytes)
                return try {
                    Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
                } finally {
                    bytes.fill(0)
                }
            }
            val username = token()
            val password = token()
            return WarpRoutedSocksCredentials(
                username,
                password,
                username.toByteArray(Charsets.US_ASCII),
                password.toByteArray(Charsets.US_ASCII),
            )
        }
    }
}
