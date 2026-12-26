package ru.ozero.desktop.vpn.windows.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.windows.WintunException

/** A data pipe must already be authenticated against the owning control-pipe process. */
internal interface WindowsPacketChannel : AutoCloseable {
    val input: DataInputStream
    val output: DataOutputStream

    /** Must interrupt pending reads and writes; retryable if it fails. */
    override fun close()
}

/** Two bounded packet pumps; neither reads from nor writes to the broker control pipe. */
internal class WindowsPacketPump(
    private val tunnel: PacketTunnelDevice,
    private val channel: WindowsPacketChannel,
    /** Wait for the device's read event, with a finite timeout so close can make progress. */
    private val awaitPacket: (Long) -> Unit,
) : AutoCloseable {
    private val stopping = AtomicBoolean(false)
    private val channelLock = Any()
    private var channelClosed = false
    private var closed = false
    private var started = false
    val failure = CompletableFuture<Throwable>()
    private val reader = Thread({ runPump(::readPackets) }, "ozero-windows-packet-input").apply { isDaemon = true }
    private val writer = Thread({ runPump(::writePackets) }, "ozero-windows-packet-output").apply { isDaemon = true }

    @Synchronized
    fun start() {
        check(!closed && !started) { "Windows packet pump cannot be started" }
        started = true
        reader.start()
        try {
            writer.start()
        } catch (error: Throwable) {
            stopping.set(true)
            runCatching(::closeChannel).onFailure(error::addSuppressed)
            reader.interrupt()
            throw error
        }
    }

    private fun runPump(action: () -> Unit) {
        try {
            action()
            if (!stopping.get()) fail(EOFException("Windows packet channel disconnected"))
        } catch (error: Throwable) {
            if (!stopping.get()) fail(error)
        }
    }

    private fun readPackets() {
        while (!stopping.get()) {
            val packet = WindowsPacketFrames.read(channel.input) ?: return
            writeWithBackpressure(packet)
        }
    }

    private fun writeWithBackpressure(packet: ByteArray) {
        var retries = MAX_SEND_RETRIES
        while (!stopping.get()) {
            try {
                tunnel.writePacket(packet)
                return
            } catch (error: WintunException) {
                if (error.windowsError != ERROR_BUFFER_OVERFLOW || retries-- == 0) throw error
                Thread.sleep(RETRY_MILLIS)
            }
        }
    }

    private fun writePackets() {
        while (!stopping.get()) {
            val packet = tunnel.readPacket()
            if (packet == null) {
                awaitPacket(READ_WAIT_MILLIS)
            } else {
                WindowsPacketFrames.write(channel.output, packet)
                channel.output.flush()
            }
        }
    }

    private fun fail(error: Throwable) {
        if (!stopping.compareAndSet(false, true)) return
        runCatching(::closeChannel).onFailure(error::addSuppressed)
        failure.complete(error)
    }

    private fun closeChannel() = synchronized(channelLock) {
        if (!channelClosed) {
            channel.close()
            channelClosed = true
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        stopping.set(true)
        closeChannel()
        reader.interrupt()
        writer.interrupt()
        for (worker in listOf(reader, writer)) {
            if (worker === Thread.currentThread()) continue
            worker.join(STOP_TIMEOUT_MILLIS)
            check(!worker.isAlive) { "Windows packet pump did not stop" }
        }
        closed = true
    }

    private companion object {
        const val ERROR_BUFFER_OVERFLOW = 111
        const val MAX_SEND_RETRIES = 8
        const val RETRY_MILLIS = 1L
        const val READ_WAIT_MILLIS = 100L
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
