package ru.ozero.desktop.engines.tgwss

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import javax.net.SocketFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class TelegramWssTransportClients(
    val warpRelay: WarpSocksRelay?,
    val primary: OkHttpClient,
    val fallback: OkHttpClient?,
)

internal fun createTelegramWssTransportClients(
    warpPort: Int?,
    warpUsername: String?,
    warpPassword: String?,
    dns: okhttp3.Dns,
    protectSocket: (Socket) -> Boolean,
    directSocketFactory: SocketFactory?,
): TelegramWssTransportClients {
    if (warpPort != null) {
        require(warpPort in 1..65_535) { "WARP SOCKS port is invalid" }
        require(
            warpUsername?.matches(Regex("[A-Za-z0-9_-]{1,255}")) == true &&
                warpPassword?.matches(Regex("[A-Za-z0-9_-]{1,255}")) == true
        ) { "Per-session WARP SOCKS credentials are required" }
    }
    val primary = OkHttpClient.Builder()
        .socketFactory(directSocketFactory ?: TelegramSocketFactory(protectSocket))
        .dns(dns)
        .proxy(Proxy.NO_PROXY)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()
    val fallback = warpPort?.let { port ->
        val username = requireNotNull(warpUsername) { "WARP SOCKS username is required" }
        val password = requireNotNull(warpPassword) { "WARP SOCKS password is required" }
        OkHttpClient.Builder()
            .socketFactory(WarpSocksSocketFactory(port, username, password))
            .proxy(Proxy.NO_PROXY)
            .dns(dns)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .build()
    }
    val relay = warpPort?.let { port ->
        WarpSocksRelay(
            port,
            requireNotNull(warpUsername) { "WARP SOCKS username is required" },
            requireNotNull(warpPassword) { "WARP SOCKS password is required" },
        )
    }
    return TelegramWssTransportClients(relay, primary, fallback)
}

class TelegramWssProxy internal constructor(
    private val webSockets: WebSocket.Factory,
    private val warpRelay: WarpSocksRelay? = null,
    private val fallbackWebSockets: WebSocket.Factory? = null,
    private val allowRawWarpFallback: Boolean = true,
    private val shutdownTimeoutMs: Long = 5_000,
    private val closeTransport: () -> Unit,
) : Closeable {
    private constructor(client: OkHttpClient, warpRelay: WarpSocksRelay?, fallback: OkHttpClient?) : this(
        client,
        warpRelay,
        fallback,
        true,
        closeTransport = {
            listOfNotNull(client, fallback).forEach {
                it.dispatcher.cancelAll()
                it.connectionPool.evictAll()
                it.dispatcher.executorService.shutdownNow()
            }
        },
    )

    private constructor(clients: TelegramWssTransportClients) : this(
        clients.primary,
        clients.warpRelay,
        clients.fallback,
    )

    constructor(
        warpPort: Int? = null,
        warpUsername: String? = null,
        warpPassword: String? = null,
        dns: okhttp3.Dns = okhttp3.Dns.SYSTEM,
        protectSocket: (Socket) -> Boolean,
        directSocketFactory: SocketFactory? = null,
    ) : this(
        createTelegramWssTransportClients(
            warpPort,
            warpUsername,
            warpPassword,
            dns,
            protectSocket,
            directSocketFactory,
        ),
    )
    private val preferred = AtomicReference(webSockets)

    private fun transports(): List<WebSocket.Factory> =
        listOfNotNull(preferred.get(), webSockets, fallbackWebSockets).distinct()

    private val closed = AtomicBoolean(false)
    private enum class TransportCloseState { OPEN, CLOSING, CLOSED }

    private val transportCloseState = AtomicReference(TransportCloseState.OPEN)
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val executorThreads = ConcurrentHashMap.newKeySet<Thread>()
    private val threadFactory = java.util.concurrent.ThreadFactory { task ->
        Thread {
            val thread = Thread.currentThread()
            executorThreads.add(thread)
            try {
                task.run()
            } finally {
                executorThreads.remove(thread)
            }
        }
    }
    private val workers = ThreadPoolExecutor(0, 128, 30, TimeUnit.SECONDS, SynchronousQueue(), threadFactory)
    private val acceptor = Executors.newSingleThreadExecutor(threadFactory)
    private var listener: ServerSocket? = null
    private var serverExitSignal: CompletableFuture<Int>? = null
    private val sent = AtomicLong()
    private val received = AtomicLong()

    val bytesOut: Long get() = sent.get()
    val bytesIn: Long get() = received.get()
    val activeConnections: Int get() = sockets.size

    fun start(port: Int = 0): Int = start(port, ::ServerSocket)

    @Synchronized
    internal fun start(port: Int, createListener: () -> ServerSocket): Int {
        check(!closed.get())
        check(listener == null)
        require(port in 0..65535)
        val server = createListener()
        val exitSignal = CompletableFuture<Int>()
        try {
            server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port))
            listener = server
            serverExitSignal = exitSignal
            acceptor.execute { accept(server, exitSignal) }
            return server.localPort
        } catch (failure: Exception) {
            listener = null
            serverExitSignal = null
            server.close()
            throw failure
        }
    }

    @Synchronized
    fun exitSignal(): CompletionStage<Int>? = serverExitSignal?.minimalCompletionStage()

    private fun accept(server: ServerSocket, exitSignal: CompletableFuture<Int>) {
        try {
            while (!closed.get()) {
                val socket = try {
                    server.accept()
                } catch (failure: IOException) {
                    if (!closed.get()) exitSignal.completeExceptionally(failure)
                    return
                }
                sockets.add(socket)
                if (closed.get()) {
                    release(socket)
                    return
                }
                try {
                    workers.execute {
                        try {
                            relay(socket)
                        } catch (_: IOException) {
                            Unit
                        } finally {
                            release(socket)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    release(socket)
                }
            }
        } catch (failure: Exception) {
            if (!closed.get()) exitSignal.completeExceptionally(failure)
        }
    }

    private fun relay(socket: Socket) {
        socket.soTimeout = 10_000
        val input = DataInputStream(socket.getInputStream())
        val output = socket.getOutputStream()
        val request = TelegramSocks.readRequest(input, output, fullTunnel = warpRelay != null) ?: return
        val destination = request.telegram
        if (destination == null) {
            val fallback = warpRelay
            if (fallback == null) {
                TelegramSocks.reply(output, 2)
            } else {
                fallback.relay(socket, input, request)
            }
            return
        }
        TelegramSocks.reply(output, 0)
        val header = readHeader(input)
        val init = TelegramInit.prepare(header, destination)
        val ws = init?.let { openRelay(socket, destination, it) }
        if (ws == null) {
            if (allowRawWarpFallback && !Thread.currentThread().isInterrupted) {
                warpRelay?.relay(socket, input, request, header)
            }
            return
        }
        try {
            socket.soTimeout = 0
            val packets = TelegramPacketReader(input, header)
            while (!closed.get() && !socket.isClosed) {
                val packet = packets.readPacket() ?: break
                if (ws.queueSize() + packet.size > 8_388_608 || !ws.send(packet.toByteString())) break
                sent.addAndGet(packet.size.toLong())
            }
        } finally {
            ws.cancel()
        }
    }

    private fun readHeader(input: DataInputStream): ByteArray {
        val buffer = ByteArray(TelegramInit.SIZE)
        var count = 0
        try {
            while (count < buffer.size) {
                val read = input.read(buffer, count, buffer.size - count)
                if (read < 0) break
                count += read
            }
        } catch (_: java.net.SocketTimeoutException) {
            return buffer.copyOf(count)
        }
        return buffer.copyOf(count)
    }

    private fun openRelay(socket: Socket, destination: TelegramDestination, init: ByteArray): WebSocket? {
        // Race hosts and routes under one deadline, committing the MTProto init exactly once.
        if (closed.get() || socket.isClosed) return null
        val routes = destination.hosts.flatMap { host -> transports().map { host to it } }
        val race = RelayRace(socket, init, routes.size)
        val attempts = mutableListOf<WebSocket>()
        var winner: WebSocket? = null
        try {
            for ((host, factory) in routes) {
                if (race.hasWinner() || closed.get() || socket.isClosed) break
                launchRelayAttempt(host, factory, race, attempts)
            }
            if (closed.get() || socket.isClosed) return null
            winner = race.awaitWinner()
            return winner
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        } finally {
            race.expire()
            attempts.filter { it !== winner }.forEach { it.cancel() }
        }
    }

    private fun launchRelayAttempt(
        host: String,
        factory: WebSocket.Factory,
        race: RelayRace,
        attempts: MutableList<WebSocket>,
    ) {
        val listener = race.listener(factory)
        try {
            attempts.add(factory.newWebSocket(request(host), listener))
        } catch (_: RuntimeException) {
            listener.failedBeforeOpen()
        }
    }

    private inner class RelayRace(
        private val socket: Socket,
        private val init: ByteArray,
        private var remaining: Int,
    ) {
        private val ready = CountDownLatch(1)
        private val lock = Any()
        private var winner: WebSocket? = null
        private var expired = false

        fun hasWinner(): Boolean = synchronized(lock) { winner != null }

        fun listener(factory: WebSocket.Factory) = Attempt(factory)

        inner class Attempt(private val factory: WebSocket.Factory) : WebSocketListener() {
            private var finished = false

            override fun onOpen(webSocket: WebSocket, response: Response) {
                val accepted = synchronized(lock) {
                    val eligible = !finished && !expired && winner == null
                    val connected = !closed.get() && !socket.isClosed
                    val protocol = response.header("Sec-WebSocket-Protocol") == "binary"
                    val canSend = eligible && connected && protocol
                    if (!canSend || !webSocket.send(init.toByteString())) {
                        finishAttempt()
                        false
                    } else {
                        winner = webSocket
                        preferred.set(factory)
                        sent.addAndGet(init.size.toLong())
                        ready.countDown()
                        true
                    }
                }
                if (!accepted) webSocket.cancel()
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!synchronized(lock) { winner === webSocket }) {
                    terminate(webSocket)
                    return
                }
                try {
                    socket.getOutputStream().apply {
                        write(bytes.toByteArray())
                        flush()
                    }
                    received.addAndGet(bytes.size.toLong())
                } catch (_: IOException) {
                    terminate(webSocket)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) = terminate(webSocket)

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = terminate(webSocket)

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish(webSocket)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = finish(webSocket)

            fun failedBeforeOpen() = synchronized(lock) { finishAttempt() }

            private fun terminate(webSocket: WebSocket) {
                finish(webSocket)
                webSocket.cancel()
            }

            private fun finish(webSocket: WebSocket) {
                val committed = synchronized(lock) {
                    finishAttempt()
                    winner === webSocket
                }
                if (committed) release(socket)
            }

            // Must be called under the race lock: callbacks may be synchronous or repeated.
            private fun finishAttempt() {
                if (finished) return
                finished = true
                remaining--
                if (remaining == 0) ready.countDown()
            }
        }

        fun awaitWinner(): WebSocket? {
            ready.await(10, TimeUnit.SECONDS)
            return synchronized(lock) {
                expired = true
                winner
            }
        }

        fun expire() = synchronized(lock) { expired = true }
    }

    internal fun probeRemote(timeoutMs: Long = 5_000): Long? {
        if (closed.get()) return null
        val probes = mutableListOf<WebSocket>()
        val factories = transports()
        val candidates = listOf(2, 4, 1, 3, 5).flatMap { dc ->
            TelegramDestination(dc, false).hosts.flatMap { host -> factories.map { host to it } }
        }
        val race = ProbeRace(candidates.size)
        try {
            for ((host, factory) in candidates) {
                if (race.hasWinner() || closed.get()) break
                launchProbeAttempt(host, factory, race, probes)
            }
            return race.awaitWinner(timeoutMs)
        } finally {
            race.expire()
            probes.forEach { it.cancel() }
        }
    }

    private fun launchProbeAttempt(
        host: String,
        factory: WebSocket.Factory,
        race: ProbeRace,
        probes: MutableList<WebSocket>,
    ) {
        val listener = race.Attempt(factory)
        try {
            probes.add(factory.newWebSocket(request(host), listener))
        } catch (_: RuntimeException) {
            listener.complete(false)
        }
    }

    private inner class ProbeRace(private var remaining: Int) {
        private val lock = Any()
        private val ready = CountDownLatch(1)
        private val started = System.nanoTime()
        private var latency: Long? = null
        private var expired = false

        fun hasWinner(): Boolean = synchronized(lock) { latency != null }

        fun awaitWinner(timeoutMs: Long): Long? {
            ready.await(timeoutMs, TimeUnit.MILLISECONDS)
            return synchronized(lock) {
                expired = true
                latency.takeUnless { closed.get() }
            }
        }

        fun expire() = synchronized(lock) { expired = true }

        inner class Attempt(private val factory: WebSocket.Factory) : WebSocketListener() {
            private val done = AtomicBoolean(false)

            override fun onOpen(webSocket: WebSocket, response: Response) {
                complete(response.header("Sec-WebSocket-Protocol") == "binary")
                webSocket.cancel()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = complete(false)

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = complete(false)

            fun complete(success: Boolean) {
                if (!done.compareAndSet(false, true)) return
                synchronized(lock) {
                    val accepting = !expired && !closed.get() && latency == null
                    if (success && accepting) {
                        latency = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                        preferred.set(factory)
                        ready.countDown()
                    }
                    remaining--
                    if (remaining == 0) ready.countDown()
                }
            }
        }
    }

    private fun request(host: String): Request = Request.Builder()
        .url("wss://$host/apiws")
        .header("Origin", "https://web.telegram.org")
        .header("Sec-WebSocket-Protocol", "binary")
        .build()

    private fun release(socket: Socket) {
        runCatching { socket.close() }
        sockets.remove(socket)
    }

    override fun close() {
        val (server, exitSignal) = synchronized(this) {
            closed.set(true)
            listener to serverExitSignal
        }
        val onExecutor = Thread.currentThread() in executorThreads
        try {
            runCatching { server?.close() }
            sockets.forEach(::release)
            if (onExecutor) {
                acceptor.shutdown()
                workers.shutdown()
            } else {
                acceptor.shutdownNow()
                workers.shutdownNow()
            }
            warpRelay?.close()
            closeTransportOnce()
            // An executor cannot terminate until its current task returns.
            if (onExecutor) return
            try {
                val listenerStopped = acceptor.awaitTermination(shutdownTimeoutMs, TimeUnit.MILLISECONDS)
                val workersStopped = workers.awaitTermination(shutdownTimeoutMs, TimeUnit.MILLISECONDS)
                if (!listenerStopped || !workersStopped) throw IOException("TGWSS workers did not stop")
            } catch (failure: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IOException("Interrupted while stopping TGWSS workers", failure)
            }
        } finally {
            if (onExecutor) {
                // Wake other relays waiting for a WebSocket; this thread cannot await itself.
                acceptor.shutdownNow()
                workers.shutdownNow()
            }
            exitSignal?.complete(0)
        }
    }

    private fun closeTransportOnce() {
        if (transportCloseState.get() == TransportCloseState.CLOSED) return
        if (!transportCloseState.compareAndSet(TransportCloseState.OPEN, TransportCloseState.CLOSING)) {
            if (transportCloseState.get() == TransportCloseState.CLOSED) return
            throw IOException("TGWSS transport shutdown is in progress")
        }
        try {
            closeTransport()
            transportCloseState.set(TransportCloseState.CLOSED)
        } finally {
            transportCloseState.compareAndSet(TransportCloseState.CLOSING, TransportCloseState.OPEN)
        }
    }
}
