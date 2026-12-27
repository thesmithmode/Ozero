package ru.ozero.desktop.engines.warp

import java.io.DataInputStream
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.concurrent.atomic.AtomicBoolean

internal data class WarpSocksUdpRequest(
    val host: String,
    val port: Int,
    val encodedAddress: ByteArray,
    val payload: ByteArray,
)

internal interface ScopedWarpUdpOwner {
    fun isActive(): Boolean
    fun onConfirmedReply()
    fun acquire(): WarpScopedDatagramAssociation
    fun trackLocal(socket: DatagramSocket)
    fun releaseLocal(socket: DatagramSocket)
    fun releaseRemote(association: WarpScopedDatagramAssociation)
    fun decode(frame: ByteArray): WarpSocksUdpRequest?
    fun resolve(host: String, port: Int): List<InetSocketAddress>
    fun watch(name: String, action: () -> Unit)
}

internal fun relayScopedWarpUdpAssociation(
    client: Socket,
    input: DataInputStream,
    requestedPort: Int,
    owner: ScopedWarpUdpOwner,
) = relayScopedWarpUdpAssociation(client, input, requestedPort, owner) {
    DatagramChannel.open(StandardProtocolFamily.INET)
}

internal fun relayScopedWarpUdpAssociation(
    client: Socket,
    input: DataInputStream,
    requestedPort: Int,
    owner: ScopedWarpUdpOwner,
    openDownstream: () -> DatagramChannel,
) {
    // A disconnected control socket must not leak an untracked UDP file descriptor.
    val output = client.getOutputStream()
    val downstream = openDownstream()
    var association: WarpScopedDatagramAssociation? = null
    var replied = false
    try {
        downstream.bind(InetSocketAddress("127.0.0.1", 0))
        downstream.configureBlocking(false)
        owner.trackLocal(downstream.socket())
        association = owner.acquire()
        if (!owner.isActive()) throw IOException("WARP target route closed before UDP association")
        val localPort = (downstream.localAddress as InetSocketAddress).port
        output.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, (localPort shr 8).toByte(), localPort.toByte()))
        output.flush()
        replied = true
        client.soTimeout = 0
        val controlClosed = AtomicBoolean(false)
        val childClosed = AtomicBoolean(false)
        owner.watch("ozero-warp-socks-scoped-udp-control") {
            try {
                input.read()
            } catch (_: IOException) {
                Unit
            } finally {
                controlClosed.set(true)
            }
        }
        val childControl = association.controlSocket
        owner.watch("ozero-warp-socks-helper-udp-control") {
            try {
                childControl.getInputStream().read()
            } catch (_: IOException) {
                Unit
            } finally {
                childClosed.set(true)
            }
        }
        ScopedWarpUdpRelay(
            downstream, association.channel, requestedPort,
            isActive = { owner.isActive() && !controlClosed.get() && !childClosed.get() },
            decode = owner::decode,
            resolve = owner::resolve,
            onConfirmedReply = owner::onConfirmedReply,
        ).run()
    } catch (_: Exception) {
        if (!replied) {
            runCatching {
                output.write(byteArrayOf(5, 1, 0, 1, 0, 0, 0, 0, 0, 0))
                output.flush()
            }
        }
    } finally {
        releaseScopedUdpAssociation(owner, downstream, association, client)
    }
}

private fun releaseScopedUdpAssociation(
    owner: ScopedWarpUdpOwner,
    downstream: DatagramChannel,
    association: WarpScopedDatagramAssociation?,
    client: Socket,
) {
    try {
        downstream.use { owner.releaseLocal(it.socket()) }
    } finally {
        try {
            association?.let(owner::releaseRemote)
        } finally {
            runCatching(client::close)
        }
    }
}

/**
 * Both UDP sockets are loopback-only. The privileged authenticated WARP helper
 * is the only socket able to reach remote destinations. A single selector
 * handles both directions without adding latency or spinning timed polls.
 */
internal class ScopedWarpUdpRelay(
    private val downstream: DatagramChannel,
    private val upstream: DatagramChannel,
    private val requestedPort: Int,
    private val isActive: () -> Boolean,
    private val decode: (ByteArray) -> WarpSocksUdpRequest?,
    private val resolve: (String, Int) -> List<InetSocketAddress>,
    private val onConfirmedReply: () -> Unit,
) {
    private var client: InetSocketAddress? = null
    private val mappings = WarpUdpMappings(MAX_DESTINATIONS)

    fun run() {
        Selector.open().use { selector ->
            downstream.register(selector, SelectionKey.OP_READ)
            upstream.register(selector, SelectionKey.OP_READ)
            val buffer = ByteBuffer.allocate(MAX_FRAME + 1)
            while (isActive() && downstream.isOpen && upstream.isOpen) {
                selector.select(250)
                processReady(selector, buffer)
            }
        }
    }

    private fun processReady(selector: Selector, buffer: ByteBuffer) {
        val keys = selector.selectedKeys().iterator()
        while (keys.hasNext() && isActive()) {
            val key = keys.next()
            keys.remove()
            if (!key.isValid || !key.isReadable) continue
            val channel = key.channel() as DatagramChannel
            buffer.clear()
            val source = channel.receive(buffer) as? InetSocketAddress ?: continue
            if (buffer.position() > MAX_FRAME) continue
            val data = buffer.array().copyOf(buffer.position())
            if (channel === downstream) {
                forwardClient(source, data)
            } else {
                forwardHelper(data)
            }
        }
    }

    private fun forwardClient(source: InetSocketAddress, data: ByteArray) {
        if (!source.address.isLoopbackAddress) return
        if (requestedPort != 0 && source.port != requestedPort) return
        if (client?.let { it != source } == true) return
        val request = decode(data) ?: return
        for (target in resolve(request.host, request.port)) {
            if (!isActive()) break
            val address = target.address.address
            val type = if (address.size == 4) 1 else 4
            val port = byteArrayOf((target.port shr 8).toByte(), target.port.toByte())
            val frame = byteArrayOf(0, 0, 0, type.toByte()) + address + port + request.payload
            if (frame.size > MAX_FRAME) continue
            if (upstream.write(ByteBuffer.wrap(frame)) == frame.size) {
                client = source
                mappings.record(target, request.encodedAddress + port)
                return // UDP must not duplicate a datagram across DNS answers.
            }
        }
    }

    private fun forwardHelper(data: ByteArray) {
        val destination = client ?: return
        val decoded = decode(data) ?: return
        val type = decoded.encodedAddress.firstOrNull()?.toInt() ?: return
        val addressLength = when (type) {
            1 -> 4
            4 -> 16
            else -> return // the privileged transport is numeric only
        }
        val bytes = decoded.encodedAddress.drop(1).toByteArray()
        if (bytes.size != addressLength) return
        val remote = InetSocketAddress(InetAddress.getByAddress(bytes), decoded.port)
        val original = mappings.replyAddress(remote) ?: return
        val frame = byteArrayOf(0, 0, 0) + original + decoded.payload
        if (frame.size > MAX_FRAME || !isActive()) return
        if (downstream.send(ByteBuffer.wrap(frame), destination) == frame.size && mappings.markDelivered(remote)) {
            runCatching { onConfirmedReply() }
        }
    }

    private companion object {
        const val MAX_DESTINATIONS = 64
        const val MAX_FRAME = 65_507
    }
}
