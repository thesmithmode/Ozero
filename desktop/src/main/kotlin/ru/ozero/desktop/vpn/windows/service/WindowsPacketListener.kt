package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/** One service-created named-pipe instance. Neither identity nor lease comes from a claimed PID. */
internal interface WindowsPacketPipeSession : AutoCloseable {
    val channel: WindowsPacketChannel

    fun accept(cancelled: () -> Boolean): Boolean

    /** Reads only the fixed lease identifier, with a bounded deadline. */
    fun readLeaseId(cancelled: () -> Boolean): UUID?

    /** Obtains the native pipe client PID, impersonates it, and authenticates its token and image. */
    fun authenticate(): WindowsPipeCaller

    /** Interrupts pending operations without releasing a handle used by another thread. */
    fun abort()

    /** Releases the instance after all pumps have stopped; retryable on failure. */
    override fun close()
}

/**
 * A single owner may attach once. Rejected connections are disposed and a fresh pipe is exposed;
 * packet traffic starts only after the native caller and the active control lease both match.
 */
internal class WindowsPacketListener(
    private val expectedCaller: WindowsPipeCaller,
    private val leaseId: UUID,
    private val device: WindowsOwnedPacketDevice,
    private val openPipe: () -> WindowsPacketPipeSession,
    private val requireOwner: (WindowsPipeCaller, UUID) -> Unit,
) : AutoCloseable {
    private val stopping = AtomicBoolean(false)
    private val sessionLock = Any()

    @Volatile private var session: WindowsPacketPipeSession? = openPipe()

    @Volatile private var pump: WindowsPacketPump? = null

    @Volatile private var pendingPipeCleanup: AutoCloseable? = null

    private var closed = false
    val failure = CompletableFuture<Throwable>()
    private val worker = Thread(::run, "ozero-windows-packet-listener").apply { isDaemon = true }

    fun start() {
        try {
            worker.start()
        } catch (error: Throwable) {
            try {
                close()
            } catch (cleanupFailure: Throwable) {
                error.addSuppressed(cleanupFailure)
                throw WindowsPacketListenerStartFailure(this, error)
            }
            throw error
        }
    }

    private fun run() {
        try {
            while (!stopping.get() && pump == null) {
                val candidate = checkNotNull(session)
                val accepted = candidate.accept(stopping::get)
                if (!stopping.get()) {
                    if (accepted && isAuthorized(candidate)) {
                        if (!stopping.get()) runAuthorized(candidate)
                    } else {
                        retireRejected(candidate)
                    }
                }
            }
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!stopping.get()) failure.complete(IOException("Packet listener was interrupted"))
        } catch (error: ExecutionException) {
            if (!stopping.get()) failure.complete(IOException("Packet pump failed", error.cause))
        } catch (error: WindowsPacketListenerStartFailure) {
            pendingPipeCleanup = error.retained
            if (!stopping.get()) failure.complete(error)
        } catch (error: Throwable) {
            if (!stopping.get()) failure.complete(error)
        }
    }

    private fun runAuthorized(candidate: WindowsPacketPipeSession) {
        candidate.channel.output.writeByte(1)
        candidate.channel.output.flush()
        val activePump = WindowsPacketPump(device.tunnel, candidate.channel, device.awaitPacket)
        pump = activePump
        activePump.start()
        val problem = activePump.failure.get()
        if (!stopping.get()) failure.complete(problem)
    }

    private fun isAuthorized(candidate: WindowsPacketPipeSession): Boolean {
        return try {
            if (candidate.readLeaseId(stopping::get) != leaseId) return false
            val caller = candidate.authenticate()
            if (caller != expectedCaller) return false
            requireOwner(caller, leaseId)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun retireRejected(candidate: WindowsPacketPipeSession) {
        candidate.abort()
        candidate.close()
        synchronized(sessionLock) {
            if (session === candidate) session = null
            if (!stopping.get()) session = openPipe()
        }
    }

    @Synchronized
    override fun close() {
        if (closed) return
        stopping.set(true)
        synchronized(sessionLock) { session }?.abort()
        worker.interrupt()
        if (worker !== Thread.currentThread()) {
            worker.join(STOP_TIMEOUT_MILLIS)
            check(!worker.isAlive) { "Windows packet listener did not stop" }
        }
        pump?.close()
        pump = null
        synchronized(sessionLock) { session }?.close()
        synchronized(sessionLock) { session = null }
        pendingPipeCleanup?.close()
        pendingPipeCleanup = null
        closed = true
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
    }
}
