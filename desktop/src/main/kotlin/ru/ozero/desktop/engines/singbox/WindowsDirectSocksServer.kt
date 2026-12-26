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
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.service.WindowsDirectClientFlow
import ru.ozero.desktop.vpn.windows.service.WindowsDirectTransport
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectDestination
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol.DirectIdentity

/** Loopback-only classifier adapter. Actual outbound sockets and their guard belong to the service. */
internal class WindowsDirectSocksServer(
    private val ownsPair: (Int, Long, Int, Long) -> Boolean = WindowsPolicySocksSocketOwnership::isOwnedPair,
    private val ownsUdp: (Int, Long) -> Boolean = WindowsPolicySocksSocketOwnership::ownsUdpPort,
    private val closeTimeoutMillis: Long = CLOSE_TIMEOUT_MS,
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
        check(!stopping && listener != null && activation == null && pid > 0) { "Direct SOCKS activation is invalid" }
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
        if (!authenticate(input, output)) return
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

    private fun authenticate(input: DataInputStream, output: DataOutputStream): Boolean {
        if (input.readUnsignedByte() != 1) return false
        val user = ByteArray(input.readUnsignedByte())
        try {
            input.readFully(user)
            val password = ByteArray(input.readUnsignedByte())
            try {
                input.readFully(password)
                val expectedUser = credentials.username.toByteArray(Charsets.UTF_8)
                val expectedPassword = credentials.password.toByteArray(Charsets.UTF_8)
                val valid = try {
                    MessageDigest.isEqual(user, expectedUser) and MessageDigest.isEqual(password, expectedPassword)
                } finally {
                    expectedUser.fill(0)
                    expectedPassword.fill(0)
                }
                output.write(byteArrayOf(1, (if (valid) 0 else 1).toByte()))
                output.flush()
                return valid
            } finally {
                password.fill(0)
            }
        } finally {
            user.fill(0)
        }
    }

    private fun connect(connection: Connection, address: InetAddress, port: Int) {
        val (socket, input, output, current, identity) = connection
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
            reply(output, socket.localPort)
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
        val (socket, input, output, current, identity) = connection
        if (!address.isAnyLocalAddress && address != LOOPBACK) return
        val datagram = DatagramSocket(InetSocketAddress(LOOPBACK, 0))
        if (!register(datagram)) {
            release(datagram)
            return
        }
        try {
            datagram.soTimeout = UDP_POLL_MS
            reply(output, datagram.localPort)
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
            while (active.get()) {
                try {
                    if (input.read() < 0) break
                    // The control connection has no further client messages.
                    break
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
        val (socket, current, identity, active) = association
        val flows = association.flows
        var source: InetSocketAddress? = null
        try {
            while (active.get()) {
                val packet = DatagramPacket(ByteArray(MAX_PACKET), MAX_PACKET)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                val peer = packet.socketAddress as? InetSocketAddress ?: continue
                if (peer.address != LOOPBACK || (requestedPort != 0 && peer.port != requestedPort)) continue
                if (source != null && source != peer) continue
                if (!ownsUdp(peer.port, current.pid) || !ownsConnection(current, identity)) {
                    if (source != null) break
                    continue
                }
                val data = DataInputStream(packet.data.inputStream(packet.offset, packet.length))
                if (data.readUnsignedShort() != 0 || data.readUnsignedByte() != 0) continue
                val address = readAddress(data) ?: continue
                val port = data.readUnsignedShort()
                if (port == 0) continue
                val payload = data.readBytes()
                if (payload.size > MAX_DATAGRAM) continue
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
        val (socket, current, identity, active) = association
        val thread = spawnThread("ozero-direct-socks-udp-return") {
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
        val snapshot = resources.sortedBy {
            when (it) {
                is ServerSocket, is Socket, is DatagramSocket -> 0
                else -> 1
            }
        }
        val attempts = snapshot.map(::requestClose)
        try {
            for (result in attempts) {
                val nanos = remaining()
                if (result == null || nanos == 0L || !result.get(nanos, TimeUnit.NANOSECONDS)) failed = true
            }
            if (!workers.awaitTermination(remaining(), TimeUnit.NANOSECONDS)) failed = true
            for (thread in threads.toList()) {
                if (thread == Thread.currentThread()) continue
                val nanos = remaining()
                if (nanos > 0) thread.join(TimeUnit.NANOSECONDS.toMillis(nanos).coerceAtLeast(1))
                if (thread.isAlive) failed = true
            }
            // A worker may have registered a late flow after the initial snapshot.
            for (result in resources.toList().map(::requestClose)) {
                val nanos = remaining()
                if (result == null || nanos == 0L || !result.get(nanos, TimeUnit.NANOSECONDS)) failed = true
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            failed = true
        } catch (_: TimeoutException) {
            failed = true
        } catch (_: java.util.concurrent.ExecutionException) {
            failed = true
        }
        synchronized(lock) {
            failed = failed || cleanupFailed || resources.isNotEmpty() || threads.isNotEmpty() || closings.isNotEmpty()
            cleanupFailed = false
        }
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

        fun secret(): String {
            val bytes = ByteArray(24)
            SecureRandom().nextBytes(bytes)
            return try {
                Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            } finally {
                bytes.fill(0)
            }
        }

        fun readAddress(input: DataInputStream): InetAddress? {
            val size = when (input.readUnsignedByte()) {
                1 -> 4
                4 -> 16
                else -> return null
            }
            return InetAddress.getByAddress(ByteArray(size).also(input::readFully))
        }

        fun addressHeader(address: InetAddress, port: Int): ByteArray {
            val bytes = address.address
            return byteArrayOf((if (bytes.size == 4) 1 else 4).toByte()) + bytes +
                byteArrayOf((port ushr 8).toByte(), port.toByte())
        }

        fun reply(output: DataOutputStream, port: Int) {
            output.write(byteArrayOf(5, 0, 0))
            output.write(addressHeader(LOOPBACK, port))
            output.flush()
        }
    }
}
