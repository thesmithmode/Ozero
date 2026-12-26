package ru.ozero.desktop.vpn.windows.service

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One authenticated UI pipe and one service-owned physical socket. */
internal class WindowsDirectFlow(
    private val caller: WindowsPipeCaller,
    private val id: UUID,
    private val transport: WindowsDirectTransport,
    private val session: WindowsPacketPipeSession,
    private val authorized: () -> Boolean,
    private val onReady: () -> Unit,
    private val openSocket: () -> WindowsDirectDuplexSocket,
    private val preparePermit: () -> WindowsDirectPermit,
) : AutoCloseable {
    private val stopping = AtomicBoolean(false)
    private val attached = AtomicBoolean(false)
    private val finished = CompletableFuture<Unit>()
    private val startupFinished = CountDownLatch(1)
    private val closeLock = Any()

    @Volatile private var deadline: ScheduledFuture<*>? = null

    @Volatile private var socket: WindowsDirectDuplexSocket? = null

    @Volatile private var lease: AutoCloseable? = null

    @Volatile private var pump: WindowsDirectFlowPump? = null
    private var closed = false

    fun start(onFinished: () -> Unit) {
        finished.whenComplete { _, _ ->
            WindowsDirectFlowWorkers.cleanup.execute(onFinished)
        }
        try {
            deadline = WindowsDirectFlowWorkers.timers.schedule(
                {
                    if (attached.compareAndSet(false, true)) {
                        finished.completeExceptionally(IllegalStateException("Direct pipe timed out"))
                    }
                }, ATTACH_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS,
            )
            WindowsDirectFlowWorkers.startup.execute {
                try {
                    run()
                } finally {
                    startupFinished.countDown()
                }
            }
        } catch (failure: Throwable) {
            deadline?.cancel(false)
            startupFinished.countDown()
            finished.completeExceptionally(failure)
            throw failure
        }
    }

    private fun run() {
        try {
            check(session.accept(stopping::get)) { "Direct pipe was not accepted" }
            check(!stopping.get() && session.readLeaseId(stopping::get) == id) { "Direct pipe identity is invalid" }
            check(session.authenticate() == caller && authorized()) { "Direct pipe owner is invalid" }
            check(attached.compareAndSet(false, true)) { "Direct pipe timed out" }
            deadline?.cancel(false)
            deadline = null
            val bound = try {
                openSocket()
            } catch (failure: WindowsDirectFlowStartFailure) {
                lease = failure.retained
                throw failure
            }
            socket = bound
            check(!stopping.get() && authorized()) { "Direct flow was revoked" }
            try {
                lease = WindowsDirectFlowLease.start(bound, preparePermit())
            } catch (failure: WindowsDirectFlowStartFailure) {
                lease = failure.retained
                throw failure
            }
            check(!stopping.get() && authorized()) { "Direct flow was revoked" }
            onReady()
            session.channel.output.writeByte(1)
            session.channel.output.flush()
            val activePump = WindowsDirectFlowPump(bound, session.channel, transport, authorized)
            pump = activePump
            activePump.whenFinished { problem ->
                if (problem == null) finished.complete(Unit) else finished.completeExceptionally(problem)
            }
            activePump.start()
        } catch (failure: Throwable) {
            finished.completeExceptionally(failure)
        }
    }

    override fun close() = synchronized(closeLock) {
        if (closed) return@synchronized
        stopping.set(true)
        deadline?.cancel(false)
        deadline = null
        var failure: Throwable? = null
        try {
            session.abort()
        } catch (error: Throwable) {
            failure = error
        }
        try {
            socket?.shutdown()
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        if (!startupFinished.await(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            val error = IllegalStateException("Direct flow startup did not stop")
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        failure?.let { throw it }
        pump?.close()
        pump = null
        val activeLease = lease
        if (activeLease != null) {
            activeLease.close()
            lease = null
            socket = null
        } else {
            socket?.close()
            socket = null
        }
        session.close()
        closed = true
    }

    private companion object {
        const val STOP_TIMEOUT_SECONDS = 6L
        const val ATTACH_TIMEOUT_MILLIS = 10_000L
    }
}
