package ru.ozero.desktop.engines.warp

import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject
import ru.ozero.desktop.engines.tgwss.TelegramDestination

internal data class WarpRoutedSocksEndpoint(
    val host: String,
    val port: Int,
    val username: String,
    val password: String,
) {
    init {
        require(host == LOOPBACK_HOST && port in 1..65_535)
        require(username.isNotBlank() && username.length <= MAX_CREDENTIAL_BYTES)
        require(password.isNotBlank() && password.length <= MAX_CREDENTIAL_BYTES)
    }

    fun applyToTelegramEngineConfig(configJson: String): String =
        JSONObject(configJson)
            .put(TELEGRAM_WARP_SOCKS_PORT, port)
            .put(TELEGRAM_WARP_SOCKS_USERNAME, username)
            .put(TELEGRAM_WARP_SOCKS_PASSWORD, password)
            .toString()

    private companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val TELEGRAM_WARP_SOCKS_PORT = "warpSocksPort"
        const val TELEGRAM_WARP_SOCKS_USERNAME = "warpSocksUsername"
        const val TELEGRAM_WARP_SOCKS_PASSWORD = "warpSocksPassword"
        const val MAX_CREDENTIAL_BYTES = 255
    }
}

internal class WarpRoutedSocksServer(
    private val routeActive: () -> Boolean,
    private val connector: WarpTargetSocketConnector? = null,
) : Closeable {
    private val closed = AtomicBoolean(false)
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val upstreams = ConcurrentHashMap.newKeySet<WarpTargetSocketConnection>()
    private val relayThreads = ConcurrentHashMap.newKeySet<Thread>()
    private val credentials = WarpRoutedSocksCredentials.create()
    private val workers = ThreadPoolExecutor(0, MAX_CLIENTS, 30, TimeUnit.SECONDS, SynchronousQueue())

    @Volatile
    private var listener: ServerSocket? = null

    @Volatile
    private var acceptor: Thread? = null

    @Synchronized
    fun start(): WarpRoutedSocksEndpoint {
        check(!closed.get()) { "WARP SOCKS server is closed" }
        listener?.let { return endpoint(it.localPort) }
        var server: ServerSocket? = null
        try {
            check(isRouteActive()) { "WARP route lease is not active" }
            check(connector != null) { "A platform-managed Telegram WARP connector is required" }
            val startedServer = ServerSocket()
            server = startedServer
            startedServer.reuseAddress = false
            startedServer.soTimeout = ROUTE_POLL_TIMEOUT_MS
            startedServer.bind(InetSocketAddress(LOOPBACK, 0), MAX_CLIENTS)
            listener = startedServer
            acceptor = Thread({ accept(startedServer) }, "ozero-warp-routed-socks").apply {
                isDaemon = true
                start()
            }
            return endpoint(startedServer.localPort)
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
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), if (acceptsPasswordAuth) USERNAME_PASSWORD.toByte() else NO_ACCEPTABLE.toByte()))
            output.flush()
            if (!acceptsPasswordAuth || !authenticate(input, output)) return
            val request = readRequest(input, output) ?: return
            if (!isRouteActive()) {
                reply(output, SOCKS_GENERAL_FAILURE)
                return
            }
            connect(client, input, output, request)
        } catch (_: IOException) {
            Unit
        }
    }

    private fun authenticate(input: DataInputStream, output: java.io.OutputStream): Boolean {
        if (input.readUnsignedByte() != USERNAME_PASSWORD) return false
        val usernameLength = input.readUnsignedByte()
        if (usernameLength !in 1..MAX_CREDENTIAL_BYTES) return false
        val username = ByteArray(usernameLength)
        try {
            input.readFully(username)
            val passwordLength = input.readUnsignedByte()
            if (passwordLength !in 1..MAX_CREDENTIAL_BYTES) return false
            val password = ByteArray(passwordLength)
            try {
                input.readFully(password)
                return synchronized(credentials) {
                    val valid = !closed.get() && credentials.matches(username, password)
                    val accepted = valid && !closed.get()
                    output.write(byteArrayOf(USERNAME_PASSWORD.toByte(), if (accepted) AUTH_SUCCESS.toByte() else AUTH_FAILURE.toByte()))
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

    private fun connect(client: Socket, input: DataInputStream, output: java.io.OutputStream, request: SocksRequest) {
        val target = numericTelegramTarget(request)
        if (target == null) {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return
        }
        val activeConnector = connector ?: run {
            reply(output, SOCKS_GENERAL_FAILURE)
            return
        }
        if (!isRouteActive()) {
            reply(output, SOCKS_GENERAL_FAILURE)
            return
        }
        val connection = try {
            activeConnector.connect(target, CONNECT_TIMEOUT_MS)
        } catch (_: Exception) {
            reply(output, if (isRouteActive()) SOCKS_HOST_UNREACHABLE else SOCKS_GENERAL_FAILURE)
            return
        }
        upstreams += connection
        if (connection.target != target || !connection.socket.isConnected || connection.socket.isClosed) {
            release(connection)
            reply(output, SOCKS_GENERAL_FAILURE)
            return
        }
        val upstream = connection.socket
        if (!isRouteActive()) {
            release(connection)
            reply(output, SOCKS_GENERAL_FAILURE)
            return
        }
        upstream.soTimeout = ROUTE_POLL_TIMEOUT_MS
        client.soTimeout = ROUTE_POLL_TIMEOUT_MS
        reply(output, SOCKS_OK)
        val down = startTrackedThread("ozero-warp-socks-down") {
            try {
                copy(upstream, client)
            } finally {
                runCatching { client.close() }
                release(connection)
            }
        }
        try {
            copy(client, upstream, input)
            runCatching { upstream.shutdownOutput() }
            if (!awaitThread(down)) throw IOException("WARP SOCKS TCP relay did not stop")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            release(connection)
            runCatching { client.close() }
        }
    }

    private fun numericTelegramTarget(request: SocksRequest): InetSocketAddress? {
        if (request.port != TELEGRAM_WSS_PORT || TelegramDestination.resolve(request.host, request.port) == null) return null
        val rawAddress = request.address
        if (rawAddress.size != 5 || rawAddress[0].toInt() != SOCKS_IPV4) return null
        val address = runCatching { InetAddress.getByAddress(rawAddress.copyOfRange(1, rawAddress.size)) }.getOrNull()
        if (address !is Inet4Address || address.hostAddress != request.host) return null
        return InetSocketAddress(address, request.port)
    }

    private fun copy(source: Socket, destination: Socket, stream: java.io.InputStream? = null) {
        val input = stream ?: runCatching { source.getInputStream() }.getOrNull() ?: return
        val output = runCatching { destination.getOutputStream() }.getOrNull() ?: return
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        try {
            while (!closed.get() && isRouteActive()) {
                val count = try {
                    input.read(buffer)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (count < 0) break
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

    private fun readRequest(input: DataInputStream, output: java.io.OutputStream): SocksRequest? {
        if (input.readUnsignedByte() != SOCKS_VERSION) return null
        val command = input.readUnsignedByte()
        if (input.readUnsignedByte() != 0) return null
        if (command != SOCKS_CONNECT) {
            reply(output, SOCKS_COMMAND_UNSUPPORTED)
            return null
        }
        val type = input.readUnsignedByte()
        val address = readAddress(input, output, type) ?: return null
        val port = input.readUnsignedShort()
        if (port == 0) {
            reply(output, SOCKS_ADDRESS_UNSUPPORTED)
            return null
        }
        return SocksRequest(command, address.first, port, address.second)
    }

    private fun readAddress(
        input: DataInputStream,
        output: java.io.OutputStream,
        type: Int,
    ): Pair<String, ByteArray>? = try {
        when (type) {
            SOCKS_IPV4 -> {
                val bytes = ByteArray(4).also(input::readFully)
                InetAddress.getByAddress(bytes).hostAddress to (byteArrayOf(SOCKS_IPV4.toByte()) + bytes)
            }
            SOCKS_IPV6 -> {
                input.skipBytes(16)
                reply(output, SOCKS_ADDRESS_UNSUPPORTED)
                null
            }
            SOCKS_DOMAIN -> {
                val size = input.readUnsignedByte()
                if (size !in 1..MAX_DOMAIN_BYTES) {
                    reply(output, SOCKS_ADDRESS_UNSUPPORTED)
                    return null
                }
                val bytes = ByteArray(size).also(input::readFully)
                val raw = bytes.toString(Charsets.US_ASCII)
                if (bytes.any { it.toInt() !in 0x21..0x7e }) {
                    reply(output, SOCKS_ADDRESS_UNSUPPORTED)
                    null
                } else {
                    raw to byteArrayOf(SOCKS_DOMAIN.toByte())
                }
            }
            else -> {
                reply(output, SOCKS_ADDRESS_UNSUPPORTED)
                null
            }
        }
    } catch (_: IOException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun reply(output: java.io.OutputStream, status: Int) {
        output.write(byteArrayOf(SOCKS_VERSION.toByte(), status.toByte(), 0, SOCKS_IPV4.toByte(), 0, 0, 0, 0, 0, 0))
        output.flush()
    }

    private fun release(socket: Socket) {
        clients.remove(socket)
        runCatching { socket.close() }
    }

    private fun release(connection: WarpTargetSocketConnection) {
        try {
            connection.close()
            upstreams.remove(connection)
        } catch (_: Exception) {
            Unit
        }
    }

    private fun isRouteActive(): Boolean = !closed.get() && runCatching(routeActive).getOrDefault(false)

    private fun closeResources() {
        val shouldClose = synchronized(credentials) {
            if (!closed.compareAndSet(false, true)) false else {
                credentials.wipe()
                true
            }
        }
        if (shouldClose) {
            runCatching { listener?.close() }
            clients.forEach(::release)
            workers.shutdownNow()
        }
        upstreams.toList().forEach(::release)
    }

    @Synchronized
    override fun close() {
        closeResources()
        if (!awaitThread(acceptor)) throw IOException("WARP SOCKS accept loop did not stop")
        if (!workers.awaitTermination(CLOSE_WAIT_MS, TimeUnit.MILLISECONDS)) {
            throw IOException("WARP SOCKS connections did not stop")
        }
        relayThreads.toList().forEach { thread ->
            if (!awaitThread(thread)) throw IOException("WARP SOCKS relay thread did not stop")
        }
        if (upstreams.isNotEmpty()) throw IOException("WARP SOCKS target leases did not close")
    }

    private fun startTrackedThread(name: String, action: () -> Unit): Thread = Thread({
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

    private fun awaitThread(thread: Thread?): Boolean {
        if (thread == null || thread === Thread.currentThread()) return true
        return try {
            thread.join(CLOSE_WAIT_MS)
            !thread.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    private data class SocksRequest(val command: Int, val host: String, val port: Int, val address: ByteArray)

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        private const val SOCKS_VERSION = 5
        private const val USERNAME_PASSWORD = 2
        private const val AUTH_SUCCESS = 0
        private const val AUTH_FAILURE = 1
        private const val NO_ACCEPTABLE = 0xff
        private const val SOCKS_CONNECT = 1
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
        private const val MAX_DOMAIN_BYTES = 253
        private const val COPY_BUFFER_SIZE = 16 * 1024
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val ROUTE_POLL_TIMEOUT_MS = 500
        private const val CLOSE_WAIT_MS = 5_000L
        private const val TELEGRAM_WSS_PORT = 443
        private const val MAX_CREDENTIAL_BYTES = 255
    }
}

internal class WarpRoutedSocksCredentials private constructor(
    username: String,
    password: String,
    private val usernameBytes: ByteArray,
    private val passwordBytes: ByteArray,
) {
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
