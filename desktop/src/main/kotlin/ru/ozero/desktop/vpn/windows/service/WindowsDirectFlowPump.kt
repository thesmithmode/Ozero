package ru.ozero.desktop.vpn.windows.service

import java.io.EOFException
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Transfers bytes only for one service-owned, destination-bound socket and one authenticated pipe. */
internal class WindowsDirectFlowPump(
    private val socket: WindowsDirectDuplexSocket,
    private val channel: WindowsPacketChannel,
    private val transport: WindowsDirectTransport,
    private val authorized: () -> Boolean,
) : AutoCloseable {
    private val stopping = AtomicBoolean(false)
    private val finished = CompletableFuture<Unit>()
    private val pendingDirections = java.util.concurrent.atomic.AtomicInteger(2)
    private val upstream = worker("send") { sendLoop() }
    private val downstream = worker("receive") { receiveLoop() }
    private val workers = listOf(upstream, downstream)
    private var verifier: java.util.concurrent.ScheduledFuture<*>? = null
    private var closed = false

    @Synchronized
    fun start() {
        check(!closed && verifier == null) { "Direct flow pump has already started" }
        try {
            workers.forEach(Thread::start)
            verifier = WindowsDirectFlowWorkers.timers.scheduleWithFixedDelay(
                {
                    try {
                        check(authorized()) { "Direct flow ownership expired" }
                    } catch (failure: Throwable) {
                        if (!stopping.get()) finished.completeExceptionally(failure)
                    }
                },
                0,
                VERIFY_INTERVAL_MILLIS,
                TimeUnit.MILLISECONDS,
            )
        } catch (failure: Throwable) {
            runCatching(::close).onFailure(failure::addSuppressed)
            throw failure
        }
    }

    fun awaitFinished() = finished.get()

    fun awaitFinished(timeoutMillis: Long) = finished.get(timeoutMillis, TimeUnit.MILLISECONDS)

    fun whenFinished(action: (Throwable?) -> Unit) {
        finished.whenComplete { _, failure -> action(failure) }
    }

    private fun worker(name: String, action: () -> Unit) = Thread({
        try {
            action()
            if (pendingDirections.decrementAndGet() == 0 || transport == WindowsDirectTransport.UDP) {
                finished.complete(Unit)
            }
        } catch (failure: Throwable) {
            if (stopping.get()) finished.complete(Unit) else finished.completeExceptionally(failure)
        }
    }, "ozero-direct-$name").apply { isDaemon = true }

    private fun sendLoop() {
        val buffer = ByteArray(MAX_DATAGRAM_BYTES)
        while (!stopping.get()) {
            if (transport == WindowsDirectTransport.TCP) {
                val count = channel.input.readUnsignedShort()
                require(count <= STREAM_BUFFER_BYTES) { "Direct stream frame exceeds the limit" }
                if (count == 0) {
                    socket.shutdownWrite()
                    return
                }
                channel.input.readFully(buffer, 0, count)
                check(authorized()) { "Direct stream ownership expired" }
                socket.write(buffer, 0, count)
            } else {
                val size = try {
                    channel.input.readUnsignedShort()
                } catch (_: EOFException) {
                    return
                }
                require(size <= MAX_DATAGRAM_BYTES) { "Direct datagram exceeds the limit" }
                channel.input.readFully(buffer, 0, size)
                check(authorized()) { "Direct datagram ownership expired" }
                socket.sendDatagram(buffer, size)
            }
        }
    }

    private fun receiveLoop() {
        val buffer = ByteArray(MAX_DATAGRAM_BYTES)
        while (!stopping.get()) {
            if (transport == WindowsDirectTransport.TCP) {
                val count = socket.read(buffer, 0, STREAM_BUFFER_BYTES)
                if (count < 0) {
                    channel.output.writeShort(0)
                    channel.output.flush()
                    return
                }
                if (count > 0) {
                    check(authorized()) { "Direct stream ownership expired" }
                    channel.output.writeShort(count)
                    channel.output.write(buffer, 0, count)
                }
            } else {
                val count = socket.receiveDatagram(buffer)
                require(count in 0..MAX_DATAGRAM_BYTES) { "Direct datagram exceeds the limit" }
                check(authorized()) { "Direct datagram ownership expired" }
                channel.output.writeShort(count)
                channel.output.write(buffer, 0, count)
            }
            channel.output.flush()
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        stopping.set(true)
        verifier?.cancel(true)
        verifier = null
        var failure: Throwable? = null
        try {
            channel.close()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            socket.shutdown()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        workers.forEach { it.interrupt() }
        workers.forEach {
            if (it !== Thread.currentThread()) it.join(TimeUnit.SECONDS.toMillis(STOP_TIMEOUT_SECONDS))
        }
        if (workers.any { it.isAlive && it !== Thread.currentThread() }) {
            val error = IOException("Direct flow workers did not stop")
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        failure?.let { throw it }
        closed = true
    }

    private companion object {
        const val MAX_DATAGRAM_BYTES = 65_507
        const val STREAM_BUFFER_BYTES = 16 * 1024
        const val VERIFY_INTERVAL_MILLIS = 500L
        const val STOP_TIMEOUT_SECONDS = 5L
    }
}
