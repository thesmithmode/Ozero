package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard

/** A service-owned socket must remain exclusively bound until its WFP permit is removed. */
internal interface WindowsDirectBoundSocket : AutoCloseable {
    val flow: WindowsEgressGuard.UnderlayFlow
    /** Unblocks pending I/O without releasing the bound local port. */
    fun shutdown()

    /** Connects only the destination used when creating the bound socket. */
    fun connect()
}

/** Owns the WFP session before installation, including any partially installed filters. */
internal interface WindowsDirectPermit : AutoCloseable {
    fun install(socket: WindowsDirectBoundSocket)
}

internal class WindowsDirectFlowStartFailure(val retained: AutoCloseable, cause: Throwable) :
    IOException("Windows direct flow cleanup is incomplete", cause)

/**
 * Service-side resource ordering for a single physical socket and its exact WFP permit.
 * The caller owns the returned lease and must retain a failed cleanup until retry succeeds.
 */
internal class WindowsDirectFlowLease private constructor(
    private var socket: WindowsDirectBoundSocket?,
    private var permit: AutoCloseable?,
) : AutoCloseable {
    private var stopped = false
    private var closed = false

    @Synchronized
    override fun close() {
        if (closed) return
        var failure: Throwable? = null
        if (!stopped) {
            try {
                socket?.shutdown()
                stopped = true
            } catch (error: Throwable) {
                failure = error
            }
        }
        try {
            permit?.close()
            permit = null
        } catch (error: Throwable) {
            if (failure == null) failure = error else failure.addSuppressed(error)
        }
        // A still-live filter must never outlast ownership of its exclusive local port.
        if (permit == null) {
            try {
                socket?.close()
                socket = null
                closed = true
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure.addSuppressed(error)
            }
        }
        failure?.let { throw it }
    }

    companion object {
        /** The factory creates and exclusively binds the socket before permit installation. */
        fun start(
            socket: WindowsDirectBoundSocket,
            permit: WindowsDirectPermit,
        ): WindowsDirectFlowLease {
            val lease = WindowsDirectFlowLease(socket, permit)
            try {
                permit.install(socket)
                socket.connect()
                return lease
            } catch (failure: Throwable) {
                try {
                    lease.close()
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    throw WindowsDirectFlowStartFailure(lease, failure)
                }
                throw failure
            }
        }
    }
}
