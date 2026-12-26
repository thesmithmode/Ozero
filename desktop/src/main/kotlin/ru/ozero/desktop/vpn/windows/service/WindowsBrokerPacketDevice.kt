package ru.ozero.desktop.vpn.windows.service

import java.io.EOFException
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.windows.WintunException

/** The data connection aborts active I/O first and releases its handle only after both workers stop. */
internal interface WindowsPacketClientChannel : WindowsPacketChannel {
    fun release()
}

/** Nonblocking UI-side device backed by one authenticated service packet channel. */
internal class WindowsBrokerPacketDevice(
    override val name: String,
    private val channel: WindowsPacketClientChannel,
) : PacketTunnelDevice {
    private val inputPackets = ArrayBlockingQueue<ByteArray>(QUEUE_PACKETS)
    private val outputPackets = ArrayBlockingQueue<ByteArray>(QUEUE_PACKETS)
    private val stopping = AtomicBoolean(false)
    private val stateLock = Any()

    @Volatile private var failure: Throwable? = null

    private var channelReleased = false
    private var closed = false
    private var started = false
    private val reader = Thread(::runReader, "ozero-windows-packet-client-input").apply {
        isDaemon = true
    }
    private val writer = Thread(::runWriter, "ozero-windows-packet-client-output").apply {
        isDaemon = true
    }

    private fun runReader() = runWorker(::readPackets)
    private fun runWriter() = runWorker(::writePackets)

    /** Construct first so a failed startup can retain this object for cleanup. */
    @Synchronized
    fun start() {
        check(!started && !closed && !stopping.get()) { "Windows packet client cannot be started" }
        started = true
        reader.start()
        writer.start()
    }

    override fun readPacket(): ByteArray? {
        checkHealthy()
        return inputPackets.poll()
    }

    override fun writePacket(packet: ByteArray) {
        checkHealthy()
        WindowsPacketFrames.validate(packet)
        if (!outputPackets.offer(packet.copyOf())) {
            throw WintunException("Windows packet channel is backpressured", ERROR_BUFFER_OVERFLOW)
        }
        checkHealthy()
    }

    private fun checkHealthy() {
        failure?.let { throw IOException("Windows packet channel failed", it) }
        check(!stopping.get()) { "Windows packet channel is closed" }
    }

    private fun runWorker(action: () -> Unit) {
        try {
            action()
            if (!stopping.get()) fail(EOFException("Windows packet service disconnected"))
        } catch (error: Throwable) {
            if (!stopping.get()) fail(error)
        }
    }

    private fun readPackets() {
        while (!stopping.get()) {
            val packet = WindowsPacketFrames.read(channel.input) ?: return
            if (!inputPackets.offer(packet)) throw IOException("Windows packet receive queue is full")
        }
    }

    private fun writePackets() {
        while (!stopping.get()) {
            val packet = outputPackets.poll(WAIT_MILLIS, TimeUnit.MILLISECONDS) ?: continue
            WindowsPacketFrames.write(channel.output, packet)
            channel.output.flush()
        }
    }

    private fun fail(error: Throwable) {
        synchronized(stateLock) {
            if (stopping.get()) return
            failure = error
            stopping.set(true)
        }
        runCatching(channel::close).onFailure(error::addSuppressed)
        reader.interrupt()
        writer.interrupt()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        synchronized(stateLock) { stopping.set(true) }
        channel.close()
        reader.interrupt()
        writer.interrupt()
        for (worker in listOf(reader, writer)) {
            if (worker === Thread.currentThread()) continue
            worker.join(STOP_TIMEOUT_MILLIS)
            check(!worker.isAlive) { "Windows packet client worker did not stop" }
        }
        if (!channelReleased) {
            channel.release()
            channelReleased = true
        }
        inputPackets.clear()
        outputPackets.clear()
        closed = true
    }

    private companion object {
        const val QUEUE_PACKETS = 128
        const val ERROR_BUFFER_OVERFLOW = 111
        const val WAIT_MILLIS = 100L
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
