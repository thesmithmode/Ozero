package ru.ozero.desktop.engines.singbox

import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.engines.singbox.WindowsDirectSocksProtocol.addressHeader
import ru.ozero.desktop.engines.singbox.WindowsDirectSocksProtocol.authenticate
import ru.ozero.desktop.engines.singbox.WindowsDirectSocksProtocol.parseDatagram
import ru.ozero.desktop.engines.singbox.WindowsDirectSocksProtocol.readAddress
import ru.ozero.desktop.engines.singbox.WindowsDirectSocksProtocol.reply
import ru.ozero.desktop.engines.singbox.WindowsDirectSocksProtocol.secret
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.service.WindowsDirectClientFlow
import ru.ozero.desktop.vpn.windows.service.WindowsDirectTransport
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectDestination
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectIdentity

internal fun <T> snapshotForClose(values: Collection<T>): List<T> = buildList {
    for (value in values) add(value)
}

private fun awaitClosures(
    attempts: List<CompletableFuture<Boolean>?>,
    remaining: () -> Long,
): Boolean {
    var complete = true
    for (result in attempts) {
        val nanos = remaining()
        if (result == null || nanos == 0L || !result.get(nanos, TimeUnit.NANOSECONDS)) complete = false
    }
    return complete
}

private fun awaitThreads(threads: Collection<Thread>, remaining: () -> Long): Boolean {
    var complete = true
    for (thread in snapshotForClose(threads)) {
        if (thread == Thread.currentThread()) continue
        val nanos = remaining()
        if (nanos > 0) thread.join(TimeUnit.NANOSECONDS.toMillis(nanos).coerceAtLeast(1))
        if (thread.isAlive) complete = false
    }
    return complete
}

/** Loopback-only classifier adapter. Actual outbound sockets and their guard belong to the service. */
internal class WindowsDirectSocksServer(
    private val ownsPair: (Int, Long, Int, Long) -> Boolean = WindowsPolicySocksSocketOwnership::isOwnedPair,
    private val ownsUdp: (Int, Long) -> Boolean = WindowsPolicySocksSocketOwnership::ownsUdpPort,
    private val closeTimeoutMillis: Long = CLOSE_TIMEOUT_MS,
    private val onConfirmedUdp: () -> Unit = {
        ru.ozero.enginescore.RouteLogs.buffer.record(
            ru.ozero.enginescore.RouteNetwork.UDP,
            ru.ozero.enginescore.RoutePath.DIRECT,
            ru.ozero.enginescore.RouteOutbound.DIRECT,
        )
    },
    private val onConfirmedTcp: () -> Unit = {
        ru.ozero.enginescore.RouteLogs.buffer.record(
            ru.ozero.enginescore.RouteNetwork.TCP,
            ru.ozero.enginescore.RoutePath.DIRECT,
            ru.ozero.enginescore.RouteOutbound.DIRECT,
        )
    },
) : Closeable {
    init {
        require(closeTimeoutMillis in 1..CLOSE_TIMEOUT_MS)
    }

    private data class Activation(
        val pid: Long,
        val openFlow: (DirectIdentity, DirectDestination) -> WindowsDirectClientFlow,
    )

    private data class Connection(
        val socket: Socket,
        val input: DataInputStream,
        val output: DataOutputStream,
        val current: Activation,
        val identity: DirectIdentity,
    )

    private data class DatagramAssociation(
        val socket: DatagramSocket,
        val current: Activation,
        val identity: DirectIdentity,
        val active: AtomicBoolean,
        val flows: ConcurrentHashMap<DirectDestination, WindowsDirectClientFlow> = ConcurrentHashMap(),
    )

    private data class DatagramRequest(
        val peer: InetSocketAddress,
        val address: InetAddress,
        val port: Int,
        val payload: ByteArray,
    )

    private val lock = Any()
    private val resources = ConcurrentHashMap.newKeySet<AutoCloseable>()
    private val closings = mutableMapOf<AutoCloseable, CompletableFuture<Boolean>>()
    private val closeSlots = Semaphore(MAX_CLOSE_WORKERS)
    private val threads = ConcurrentHashMap.newKeySet<Thread>()
    private var cleanupFailed = false
    private val clients = Semaphore(MAX_CLIENTS)
    private val udpFlows = Semaphore(MAX_UDP_FLOWS)
    private val workers = ThreadPoolExecutor(0, MAX_WORKERS, 30, TimeUnit.SECONDS, SynchronousQueue()) { runnable ->
        Thread(runnable, "ozero-direct-socks-worker").apply {
            isDaemon = true
        }
    }
    private val credentials = SocksCredentials(secret(), secret())
    private var listener: ServerSocket? = null
    private var activation: Activation? = null
    private var stopping = false

    fun start(): WindowsDirectSocksEndpoint = synchronized(lock) {
        check(!stopping && listener == null) { "Direct SOCKS server is unavailable" }
        val server = ServerSocket()
        resources.add(server)
        try {
            server.reuseAddress = false
            server.bind(InetSocketAddress(LOOPBACK, 0), MAX_CLIENTS)
            listener = server
            check(spawnThread("ozero-direct-socks-accept") { accept(server) } != null)
            WindowsDirectSocksEndpoint(server.localPort, credentials)
        } catch (failure: Throwable) {
            listener = null
            try {
                server.close()
                resources.remove(server)
            } catch (_: Exception) {
                cleanupFailed = true
                throw RouteConfigurationException(
                    "Direct SOCKS startup cleanup is incomplete",
                    pendingCleanup = this,
                )
            }
            throw failure
        }
    }

    fun activate(
        pid: Long,
        openFlow: (DirectIdentity, DirectDestination) -> WindowsDirectClientFlow,
    ) = synchronized(lock) {
        check(!stopping && listener != null) { "Direct SOCKS activation is invalid" }
        check(activation == null && pid > 0) { "Direct SOCKS activation is invalid" }
        activation = Activation(pid, openFlow)
    }

    private fun register(resource: AutoCloseable): Boolean = synchronized(lock) {
        val admitted = !stopping && resources.size < MAX_RESOURCES
        resources.add(resource)
        admitted
    }

    private fun release(resource: AutoCloseable) {
        if (requestClose(resource) == null) {
            synchronized(lock) { cleanupFailed = true }
            failClosed()
        }
    }

    /** A stuck child close remains registered; the caller can time out and retain its guard. */
    private fun requestClose(resource: AutoCloseable): CompletableFuture<Boolean>? = synchronized(lock) {
        closings[resource]?.let { return@synchronized it }
        if (!resources.contains(resource)) return@synchronized CompletableFuture.completedFuture(true)
        if (!closeSlots.tryAcquire()) return@synchronized null
        val result = CompletableFuture<Boolean>()
        closings[resource] = result
        val thread = Thread({
            val success = try {
                resource.close()
                true
            } catch (_: Exception) {
                false
            }
            synchronized(lock) {
                if (success) resources.remove(resource) else cleanupFailed = true
                closings.remove(resource)
                closeSlots.release()
            }
            result.complete(success)
            if (!success) failClosed()
        }, "ozero-direct-socks-cleanup")
        thread.isDaemon = true
        try {
            thread.start()
        } catch (_: Throwable) {
            closings.remove(resource)
            closeSlots.release()
            cleanupFailed = true
            return@synchronized null
        }
        result
    }

    private fun accept(server: ServerSocket) {
        while (true) {
            val socket = try {
                server.accept()
            } catch (_: IOException) {
                return
            }
            if (!register(socket)) {
                release(socket)
                continue
            }
            val current = synchronized(lock) { if (stopping) null else activation }
            if (current == null || socket.inetAddress != LOOPBACK || !clients.tryAcquire()) {
                release(socket)
                continue
            }
            try {
                workers.execute {
                    try {
                        serve(socket, current)
                    } catch (_: Exception) {
                        // Refuse malformed or failed connections without logging network data.
                    } finally {
                        release(socket)
                        clients.release()
                    }
                }
            } catch (_: RuntimeException) {
                release(socket)
                clients.release()
            }
        }
    }

    private fun serve(socket: Socket, current: Activation) {
        socket.soTimeout = HANDSHAKE_TIMEOUT_MS
        if (!ownsPair(socket.port, current.pid, socket.localPort, ProcessHandle.current().pid())) return
        val input = DataInputStream(socket.getInputStream())
        val output = DataOutputStream(socket.getOutputStream())
        if (input.readUnsignedByte() != 5) return
        val count = input.readUnsignedByte()
        if (count == 0) return
        val methods = ByteArray(count).also(input::readFully)
        if (methods.none { it.toInt() == 2 }) return
        output.write(byteArrayOf(5, 2))
        output.flush()
        if (!authenticate(input, output, credentials)) return
        if (input.readUnsignedByte() != 5) return
        val command = input.readUnsignedByte()
        if (input.readUnsignedByte() != 0) return
        val address = readAddress(input) ?: return
        val port = input.readUnsignedShort()
        val identity = DirectIdentity(socket.localPort, socket.port, null)
        val connection = Connection(socket, input, output, current, identity)
        when (command) {
            1 -> if (port != 0) connect(connection, address, port)
            3 -> associate(connection, address, port)
        }
    }

    private fun connect(connection: Connection, address: InetAddress, port: Int) {
        val socket = connection.socket
        val input = connection.input
        val output = connection.output
        val current = connection.current
        val identity = connection.identity
        val destination = DirectDestination(
            RouteInputs.ip(address.hostAddress).literal,
            port,
            WindowsDirectTransport.TCP,
        )
        val flow = openFlow(current, identity, destination)
        if (!register(flow)) {
            release(flow)
            return
        }
        try {
            reply(output, LOOPBACK, socket.localPort)
            runCatching { onConfirmedTcp() }
            socket.soTimeout = 0
            val reverse = spawnThread("ozero-direct-socks-tcp-return") {
                try {
                    while (true) {
                        val length = flow.input.readUnsignedShort()
                        if (length == 0) {
                            socket.shutdownOutput()
                            break
                        }
                        if (length > MAX_FRAME) throw IOException("Invalid Direct stream frame")
                        val bytes = ByteArray(length).also(flow.input::readFully)
                        output.write(bytes)
                        output.flush()
                    }
                } catch (_: Exception) {
                    release(socket)
                }
            } ?: return
            val buffer = ByteArray(MAX_FRAME)
            while (true) {
                val length = input.read(buffer)
                if (length < 0) break
                if (length == 0) continue
                flow.output.writeShort(length)
                flow.output.write(buffer, 0, length)
                flow.output.flush()
            }
            flow.output.writeShort(0)
            flow.output.flush()
            reverse.join()
        } finally {
            release(flow)
        }
    }

    private fun associate(connection: Connection, address: InetAddress, port: Int) {
        val socket = connection.socket
        val input = connection.input
        val output = connection.output
        val current = connection.current
        val identity = connection.identity
        if (!address.isAnyLocalAddress && address != LOOPBACK) return
        val datagram = DatagramSocket(InetSocketAddress(LOOPBACK, 0))
        if (!register(datagram)) {
            release(datagram)
            return
        }
        try {
            datagram.soTimeout = UDP_POLL_MS
            reply(output, LOOPBACK, datagram.localPort)
            val active = AtomicBoolean(true)
            val association = DatagramAssociation(datagram, current, identity, active)
            val thread = spawnThread("ozero-direct-socks-udp") {
                try {
                    relayDatagrams(association, port)
                } finally {
                    active.set(false)
                }
            } ?: return
            socket.soTimeout = UDP_POLL_MS
            var controlOpen = true
            while (active.get() && controlOpen) {
                try {
                    // The control connection has no further client messages.
                    input.read()
                    controlOpen = false
                } catch (_: SocketTimeoutException) {
                    // Recheck relay liveness while preserving an idle control connection.
                }
            }
            active.set(false)
            release(datagram)
            thread.join(HALF_CLOSE_TIMEOUT_MS)
        } finally {
            release(datagram)
        }
    }

    private fun relayDatagrams(association: DatagramAssociation, requestedPort: Int) {
        val active = association.active
        val flows = association.flows
        var source: InetSocketAddress? = null
        try {
            while (active.get()) {
                val request = readDatagram(association, requestedPort, source) ?: continue
                val peer = request.peer
                val address = request.address
                val port = request.port
                val payload = request.payload
                if (source == null) source = peer
                val destination = DirectDestination(
                    RouteInputs.ip(address.hostAddress).literal,
                    port,
                    WindowsDirectTransport.UDP,
                )
                val flow = flows[destination]
                    ?: openDatagramFlow(association, peer, address, destination, flows)
                    ?: continue
                try {
                    flow.output.writeShort(payload.size)
                    flow.output.write(payload)
                    flow.output.flush()
                } catch (_: Exception) {
                    releaseDatagramFlow(association, destination, flow)
                }
            }
        } catch (_: Exception) {
            // Invalid, disconnected, or failed associations are closed without logging traffic.
        } finally {
            active.set(false)
            for ((destination, flow) in flows) {
                releaseDatagramFlow(association, destination, flow)
            }
        }
    }

    private fun readDatagram(
        association: DatagramAssociation,
        requestedPort: Int,
        source: InetSocketAddress?,
    ): DatagramRequest? {
        val packet = DatagramPacket(ByteArray(MAX_PACKET), MAX_PACKET)
        try {
            association.socket.receive(packet)
        } catch (_: SocketTimeoutException) {
            return null
        }
        val peer = packet.socketAddress as? InetSocketAddress ?: return null
        if (peer.address != LOOPBACK || (requestedPort != 0 && peer.port != requestedPort)) return null
        if (source != null && source != peer) return null
        val udpOwnerMatches = ownsUdp(peer.port, association.current.pid)
        val controlOwnerMatches = ownsConnection(association.current, association.identity)
        if (!udpOwnerMatches || !controlOwnerMatches) {
            if (source != null) association.active.set(false)
            return null
        }
        val payload = parseDatagram(packet, MAX_DATAGRAM) ?: return null
        return DatagramRequest(peer, payload.address, payload.port, payload.bytes)
    }

    private fun openDatagramFlow(
        association: DatagramAssociation,
        peer: InetSocketAddress,
        address: InetAddress,
        destination: DirectDestination,
        flows: MutableMap<DirectDestination, WindowsDirectClientFlow>,
    ): WindowsDirectClientFlow? {
        if (flows.size >= MAX_ASSOCIATION_FLOWS || !udpFlows.tryAcquire()) return null
        var flow: WindowsDirectClientFlow? = null
        try {
            val identity = association.identity.copy(classifierUdpPort = peer.port)
            flow = openFlow(association.current, identity, destination)
            if (!register(flow)) {
                release(flow)
                udpFlows.release()
                return null
            }
            flows[destination] = flow
            startDatagramReturn(association, peer, address, destination, flow)
            return flow
        } catch (failure: Exception) {
            if (flow != null) {
                flows.remove(destination, flow)
                release(flow)
            }
            udpFlows.release()
            throw failure
        }
    }

    private fun startDatagramReturn(
        association: DatagramAssociation,
        peer: InetSocketAddress,
        address: InetAddress,
        destination: DirectDestination,
        flow: WindowsDirectClientFlow,
    ) {
        val socket = association.socket
        val current = association.current
        val identity = association.identity
        val active = association.active
        val thread = spawnThread("ozero-direct-socks-udp-return") {
            var confirmed = false
            try {
                while (active.get()) {
                    val length = flow.input.readUnsignedShort()
                    if (length > MAX_DATAGRAM) break
                    val data = ByteArray(length).also(flow.input::readFully)
                    val header = addressHeader(address, destination.port)
                    val response = ByteArray(3 + header.size + data.size)
                    header.copyInto(response, 3)
                    data.copyInto(response, 3 + header.size)
                    if (!ownsUdp(peer.port, current.pid) || !ownsConnection(current, identity)) {
                        active.set(false)
                        break
                    }
                    socket.send(DatagramPacket(response, response.size, peer))
                    if (!confirmed) {
                        confirmed = true
                        runCatching { onConfirmedUdp() }
                    }
                }
            } catch (_: Exception) {
                // End this destination without disclosing network data.
            } finally {
                releaseDatagramFlow(association, destination, flow)
            }
        }
        check(thread != null)
    }

    private fun releaseDatagramFlow(
        association: DatagramAssociation,
        destination: DirectDestination,
        flow: WindowsDirectClientFlow,
    ) {
        if (association.flows.remove(destination, flow)) {
            release(flow)
            udpFlows.release()
        }
    }

    private fun ownsConnection(current: Activation, identity: DirectIdentity): Boolean =
        ownsPair(identity.classifierPort, current.pid, identity.uiPort, ProcessHandle.current().pid())

    private fun openFlow(
        current: Activation,
        identity: DirectIdentity,
        destination: DirectDestination,
    ): WindowsDirectClientFlow {
        synchronized(lock) {
            check(!stopping && resources.size < MAX_RESOURCES) { "Direct SOCKS server is unavailable" }
        }
        try {
            return current.openFlow(identity, destination)
        } catch (failure: RouteConfigurationException) {
            failure.pendingCleanup?.let { resource ->
                synchronized(lock) { resources.add(resource) }
                failClosed()
            }
            throw failure
        }
    }

    private fun failClosed() {
        val server = synchronized(lock) {
            stopping = true
            activation = null
            listener
        }
        if (server != null) requestClose(server)
    }

    private fun spawnThread(name: String, action: () -> Unit): Thread? = synchronized(lock) {
        if (stopping) return@synchronized null
        val thread = Thread({
            try {
                action()
            } finally {
                threads.remove(Thread.currentThread())
            }
        }, name).apply {
            isDaemon = true
        }
        threads.add(thread)
        try {
            thread.start()
        } catch (failure: Throwable) {
            threads.remove(thread)
            throw failure
        }
        thread
    }

    @Synchronized
    override fun close() {
        synchronized(lock) {
            stopping = true
            activation = null
        }
        workers.shutdownNow()
        var failed = false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(closeTimeoutMillis)
        val remaining = { (deadline - System.nanoTime()).coerceAtLeast(0) }
        val snapshot = snapshotForClose(resources).sortedBy {
            when (it) {
                is ServerSocket, is Socket, is DatagramSocket -> 0
                else -> 1
            }
        }
        val attempts = snapshot.map(::requestClose)
        try {
            if (!awaitClosures(attempts, remaining)) failed = true
            if (!workers.awaitTermination(remaining(), TimeUnit.NANOSECONDS)) failed = true
            if (!awaitThreads(threads, remaining)) failed = true
            // A worker may have registered a late flow after the initial snapshot.
            if (!awaitClosures(snapshotForClose(resources).map(::requestClose), remaining)) failed = true
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failed = true
        } catch (_: TimeoutException) {
            failed = true
        } catch (_: java.util.concurrent.ExecutionException) {
            failed = true
        }
        val incomplete = synchronized(lock) {
            val pending = cleanupFailed || resources.isNotEmpty() || threads.isNotEmpty() || closings.isNotEmpty()
            cleanupFailed = false
            pending
        }
        if (incomplete) failed = true
        if (failed) throw IOException("Direct SOCKS cleanup is incomplete")
    }

    private companion object {
        const val MAX_RESOURCES = 128
        const val MAX_CLOSE_WORKERS = 64
        const val MAX_CLIENTS = 16
        const val MAX_WORKERS = 16
        const val MAX_UDP_FLOWS = 32
        const val MAX_ASSOCIATION_FLOWS = 8
        const val MAX_FRAME = 16_384
        const val MAX_DATAGRAM = 65_485
        const val MAX_PACKET = 65_535
        const val HANDSHAKE_TIMEOUT_MS = 10_000
        const val UDP_POLL_MS = 1_000
        const val HALF_CLOSE_TIMEOUT_MS = 30_000L
        const val CLOSE_TIMEOUT_MS = 5_000L
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
