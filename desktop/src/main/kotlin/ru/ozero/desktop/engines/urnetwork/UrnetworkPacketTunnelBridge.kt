package ru.ozero.desktop.engines.urnetwork

import com.sun.jna.LastErrorException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.windows.WintunException

internal interface UrnetworkPacketBatchPort {
    fun send(batch: ByteArray): Int
    fun subscribe(onBatch: (ByteArray) -> Unit): AutoCloseable
}

internal class UrnetworkPacketTunnelBridge(
    private val tunnel: PacketTunnelDevice,
    private val sdkPort: UrnetworkPacketBatchPort,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MILLIS,
    private var ownsTunnel: Boolean = true,
) : AutoCloseable {
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val started = AtomicBoolean(false)
    private var receiveSubscription: AutoCloseable? = null
    private var senderThread: Thread? = null
    private val failure = CompletableFuture<Throwable>()

    init {
        require(pollIntervalMillis in 1L..MAX_POLL_INTERVAL_MILLIS) { "Invalid packet bridge polling interval" }
    }

    @Synchronized
    fun start(canReadPackets: () -> Boolean = { true }): CompletableFuture<Throwable> {
        check(!closed.get()) { "URnetwork packet bridge is already closed" }
        check(started.compareAndSet(false, true)) { "URnetwork packet bridge can only be started once" }
        check(running.compareAndSet(false, true)) { "URnetwork packet bridge is already running" }
        try {
            receiveSubscription = sdkPort.subscribe { batch ->
                runCatching {
                    writeBatch(batch)
                }.onFailure(::fail)
            }
            senderThread = Thread({ sendTunnelPackets(canReadPackets) }, "ozero-urnetwork-packet-pump").apply {
                isDaemon = true
                start()
            }
            return failure
        } catch (startFailure: Throwable) {
            runCatching { close() }.onFailure { cleanupFailure ->
                val cause = cleanupFailure.cause ?: cleanupFailure
                if (cause !== startFailure) startFailure.addSuppressed(cause)
            }
            throw startFailure
        }
    }

    fun isHealthy(): Boolean = running.get() &&
        !closed.get() &&
        !failure.isDone &&
        senderThread?.isAlive == true &&
        receiveSubscription != null

    /** Transfers the tunnel only after the SDK session has been established. */
    @Synchronized
    fun takeTunnelOwnership() {
        check(!closed.get()) { "URnetwork packet bridge is already closed" }
        ownsTunnel = true
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        var closeFailure: Throwable? = null
        var interrupted = false
        fun recordFailure(error: Throwable) {
            val previous = closeFailure
            if (previous == null) {
                closeFailure = error
            } else if (previous !== error) {
                previous.addSuppressed(error)
            }
        }
        fun attemptClose(action: () -> Unit) {
            try {
                action()
            } catch (error: InterruptedException) {
                interrupted = true
                recordFailure(error)
            } catch (error: Throwable) {
                recordFailure(error)
            }
        }
        attemptClose {
            receiveSubscription?.close()
            receiveSubscription = null
        }
        senderThread?.interrupt()
        attemptClose {
            val sender = senderThread
            val startedAt = System.nanoTime()
            val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(SENDER_STOP_TIMEOUT_MILLIS)
            while (sender?.isAlive == true) {
                val remaining = timeoutNanos - (System.nanoTime() - startedAt)
                if (remaining <= 0) break
                try {
                    TimeUnit.NANOSECONDS.timedJoin(sender, remaining)
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
            if (senderThread?.isAlive == true) {
                throw IllegalStateException("URnetwork packet sender did not stop")
            }
            senderThread = null
        }
        if (ownsTunnel && receiveSubscription == null && senderThread == null) {
            attemptClose { tunnel.close() }
        }
        if (interrupted) Thread.currentThread().interrupt()
        closeFailure?.let {
            closed.set(false)
            throw IllegalStateException("URnetwork packet bridge cleanup failed", it)
        }
    }

    fun stopPumping() {
        running.set(false)
    }

    private fun writeBatch(batch: ByteArray) {
        if (!running.get()) return
        // Bound time on the native callback thread across the whole batch.
        var retries = MAX_WRITE_RETRIES
        for (packet in UrnetworkPacketBatchCodec.decode(batch)) {
            retries = writePacketWithRetries(packet, retries)
            if (!running.get()) return
        }
    }

    /** Writes one packet while sharing the batch-wide backpressure retry budget; returns the budget left. */
    private fun writePacketWithRetries(packet: ByteArray, retryBudget: Int): Int {
        var retries = retryBudget
        while (running.get()) {
            try {
                tunnel.writePacket(packet)
                return retries
            } catch (error: Exception) {
                if (!isBackpressure(error) || retries == 0) throw error
                retries--
                Thread.sleep(DEFAULT_POLL_INTERVAL_MILLIS)
            }
        }
        return retries
    }

    private fun isBackpressure(error: Exception): Boolean = when (error) {
        is WintunException -> error.windowsError == ERROR_BUFFER_OVERFLOW
        // LinuxTunDevice wraps JNA's LastErrorException in NativeCallFailure and IOException.
        is IOException -> (error.cause?.cause as? LastErrorException)?.errorCode == EAGAIN
        else -> false
    }

    private fun sendTunnelPackets(canReadPackets: () -> Boolean) {
        while (running.get()) {
            try {
                if (!forwardNextTunnelPacket(canReadPackets)) return
            } catch (interrupted: InterruptedException) {
                if (running.get()) fail(interrupted)
                Thread.currentThread().interrupt()
                return
            } catch (sendFailure: Throwable) {
                fail(sendFailure)
                return
            }
        }
    }

    /** Forwards at most one tunnel packet to the SDK; returns false when the bridge stopped meanwhile. */
    private fun forwardNextTunnelPacket(canReadPackets: () -> Boolean): Boolean {
        val packet = if (canReadPackets()) tunnel.readPacket() else null
        if (packet == null) {
            TimeUnit.MILLISECONDS.sleep(pollIntervalMillis)
            return true
        }
        if (!running.get()) return false
        val accepted = sdkPort.send(UrnetworkPacketBatchCodec.encode(listOf(packet)))
        check(accepted == 1) { "URnetwork SDK did not accept the tunnel packet" }
        return true
    }

    private fun fail(error: Throwable) {
        if (failure.complete(error)) running.set(false)
    }

    companion object {
        private const val MAX_WRITE_RETRIES = 8
        private const val ERROR_BUFFER_OVERFLOW = 111
        private const val EAGAIN = 11
        private const val DEFAULT_POLL_INTERVAL_MILLIS = 2L
        private const val MAX_POLL_INTERVAL_MILLIS = 100L
        private const val SENDER_STOP_TIMEOUT_MILLIS = 2_000L
    }
}

internal object UrnetworkPacketBatchCodec {
    private const val LENGTH_PREFIX_BYTES = 2
    private const val MAX_PACKET_BYTES = 65_535
    private const val MAX_BATCH_BYTES = 4 * 1024 * 1024

    fun encode(packets: List<ByteArray>): ByteArray {
        require(packets.isNotEmpty()) { "URnetwork packet batch cannot be empty" }
        val totalSize = packets.fold(0L) { total, packet ->
            require(packet.isNotEmpty() && packet.size <= MAX_PACKET_BYTES) { "Invalid IP packet length" }
            total + LENGTH_PREFIX_BYTES + packet.size
        }
        require(totalSize <= MAX_BATCH_BYTES) { "URnetwork packet batch is too large" }
        val batch = ByteBuffer.allocate(totalSize.toInt()).order(ByteOrder.BIG_ENDIAN)
        packets.forEach { packet ->
            batch.putShort(packet.size.toShort())
            batch.put(packet)
        }
        return batch.array()
    }

    fun decode(batch: ByteArray): List<ByteArray> {
        require(batch.isNotEmpty() && batch.size <= MAX_BATCH_BYTES) { "Invalid URnetwork packet batch size" }
        val packets = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < batch.size) {
            if (batch.size - offset < LENGTH_PREFIX_BYTES) throw IOException("Truncated URnetwork packet length")
            val length = ((batch[offset].toInt() and 0xff) shl 8) or (batch[offset + 1].toInt() and 0xff)
            offset += LENGTH_PREFIX_BYTES
            if (length !in 1..MAX_PACKET_BYTES || batch.size - offset < length) {
                throw IOException("Invalid URnetwork packet frame")
            }
            packets += batch.copyOfRange(offset, offset + length)
            offset += length
        }
        return packets
    }
}
