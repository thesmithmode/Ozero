package ru.ozero.desktop.engines.fptn

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.engines.singbox.WindowsPolicySocksSocketOwnership
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.windows.service.WindowsPacketChannel
import ru.ozero.desktop.vpn.windows.service.WindowsPacketPump

internal interface WindowsFptnRelay : AutoCloseable {
    val port: Int
    val failure: CompletableFuture<Throwable>
    fun secretHex(): String
}

/** Relays one authenticated FPTN child to the UI's service-owned packet session. */
internal class WindowsFptnPacketRelay private constructor(
    private val device: PacketTunnelDevice,
    private val child: Process,
    private val server: ServerSocket,
    private val ownsSocket: (Socket, Long) -> Boolean,
    private val secret: ByteArray,
) : WindowsFptnRelay {
    override val port: Int get() = server.localPort
    override val failure = CompletableFuture<Throwable>()
    private val stopping = AtomicBoolean(false)
    private val socketLock = Any()

    @Volatile private var activeSocket: Socket? = null

    @Volatile private var pump: WindowsPacketPump? = null

    private var closed = false
    private val worker = Thread(::serve, "ozero-fptn-windows-packet-relay").apply { isDaemon = true }

    /** The one-time secret is sent only in the already established FPTN stdin request. */
    override fun secretHex(): String = secret.joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun serve() {
        try {
            var rejected = 0
            while (!stopping.get() && child.isAlive && rejected < MAX_REJECTED_CONNECTIONS) {
                val socket = try {
                    server.accept()
                } catch (_: SocketTimeoutException) {
                    continue
                }
                synchronized(socketLock) {
                    if (stopping.get()) {
                        socket.close()
                        return
                    }
                    activeSocket = socket
                }
                if (!verifyPeer(socket)) {
                    socket.close()
                    synchronized(socketLock) { activeSocket = null }
                    rejected++
                    continue
                }
                val channel = SocketChannel(socket)
                channel.output.write(secret)
                channel.output.flush()
                secret.fill(0)
                val active = WindowsPacketPump(device, channel) { Thread.sleep(PACKET_POLL_MILLIS) }
                pump = active
                active.start()
                val problem = active.failure.get()
                if (!stopping.get()) failure.complete(problem)
                return
            }
            if (!stopping.get()) failure.complete(IOException("FPTN packet relay did not authenticate its child"))
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!stopping.get()) failure.complete(IOException("FPTN packet relay was interrupted"))
        } catch (error: Throwable) {
            if (!stopping.get()) failure.complete(error)
        }
    }

    private fun verifyPeer(socket: Socket): Boolean {
        if (!socket.inetAddress.isLoopbackAddress) return false
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!stopping.get() && child.isAlive && System.nanoTime() < deadline) {
            if (ownsSocket(socket, child.pid())) return true
            Thread.sleep(25)
        }
        return false
    }

    @Synchronized
    override fun close() {
        if (closed) return
        stopping.set(true)
        server.close()
        synchronized(socketLock) { activeSocket }?.close()
        worker.interrupt()
        if (worker !== Thread.currentThread()) {
            worker.join(STOP_TIMEOUT_MILLIS)
            check(!worker.isAlive) { "FPTN packet relay did not stop" }
        }
        pump?.close()
        pump = null
        secret.fill(0)
        closed = true
    }

    private class SocketChannel(private val socket: Socket) : WindowsPacketChannel {
        override val input = DataInputStream(socket.getInputStream())
        override val output = DataOutputStream(socket.getOutputStream())
        override fun close() = socket.close()
    }

    companion object {
        private const val MAX_REJECTED_CONNECTIONS = 8
        private const val PACKET_POLL_MILLIS = 2L
        private const val STOP_TIMEOUT_MILLIS = 5_000L

        fun start(
            device: PacketTunnelDevice,
            child: Process,
            ownsSocket: (Socket, Long) -> Boolean = WindowsPolicySocksSocketOwnership::isOwned,
            random: SecureRandom = SecureRandom(),
        ): WindowsFptnPacketRelay {
            require(child.pid() > 0 && child.isAlive) { "FPTN child process is unavailable" }
            val server = ServerSocket()
            try {
                server.reuseAddress = false
                server.soTimeout = 250
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 1)
                val secret = ByteArray(32).also(random::nextBytes)
                val relay = WindowsFptnPacketRelay(device, child, server, ownsSocket, secret)
                relay.worker.start()
                return relay
            } catch (failure: Throwable) {
                runCatching(server::close).onFailure(failure::addSuppressed)
                throw failure
            }
        }
    }
}
