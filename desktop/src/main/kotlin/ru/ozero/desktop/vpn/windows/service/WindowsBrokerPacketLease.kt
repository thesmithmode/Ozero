package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

internal class WindowsBrokerPacketSession(
    val device: WindowsBrokerPacketDevice,
    val lease: AutoCloseable,
)

/** A packet lease keeps the authenticated control pipe alive while routes borrow the same pipe. */
internal class WindowsBrokerPacketLease(
    private val leaseId: UUID,
    private val shared: WindowsSharedBrokerPipe,
    private var connection: WindowsBrokerPipe,
    private val reconnect: () -> WindowsBrokerPipe,
    private val routeInUse: () -> Boolean,
    private val onClosed: (WindowsBrokerPacketLease) -> Unit,
) : AutoCloseable {
    private var closing = false
    private var stopUnknown = false
    private var stopConfirmed = false
    private var pendingClose: WindowsBrokerPipe? = null
    private var data: AutoCloseable? = null
    private var closed = false
    private val healthProbe = WindowsBrokerHealthProbe()

    @Synchronized
    fun borrow(): WindowsBrokerPipe {
        check(!closing && !closed && !stopUnknown) { "Windows packet lease is unavailable" }
        return shared.acquire()
    }

    @Synchronized
    fun attachData(resource: AutoCloseable) {
        check(!closing && !closed && !stopUnknown && data == null) { "Windows packet data channel is unavailable" }
        data = resource
    }

    @Synchronized
    fun retire() {
        closing = true
    }

    @Synchronized
    fun healthCheck(timeoutMillis: Long = 5_000) {
        check(!closing && !closed && !stopUnknown) { "Windows packet lease is unavailable" }
        try {
            val pipe = connection
            val request = WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), leaseId)
            healthProbe.exchange(pipe, request, timeoutMillis)
        } catch (failure: InterruptedException) {
            try {
                retireBroken(failure)
            } finally {
                Thread.currentThread().interrupt()
            }
            throw failure
        } catch (failure: Throwable) {
            retireBroken(failure)
            throw failure
        }
    }

    @Synchronized
    fun start(kind: WindowsPacketTunnelKind) {
        check(!closing && !closed && !stopUnknown) { "Windows packet lease is unavailable" }
        try {
            connection.exchange(WindowsNetworkBrokerProtocol.Request.StartPacket(UUID.randomUUID(), leaseId, kind))
        } catch (failure: Throwable) {
            retireBroken(failure)
            throw failure
        }
    }

    override fun close() {
        val complete = synchronized(this) { closeOwned() }
        if (complete) onClosed(this)
    }

    private fun closeOwned(): Boolean {
        if (closed) return true
        check(!routeInUse()) { "Stop dependent Windows routes before releasing the packet tunnel" }
        closing = true
        data?.close()
        data = null
        if (!stopConfirmed) {
            if (stopUnknown) {
                finishBrokenClose()
                connection = reconnect()
                stopUnknown = false
            }
            try {
                connection.exchange(WindowsNetworkBrokerProtocol.Request.StopPacket(UUID.randomUUID(), leaseId))
                stopConfirmed = true
            } catch (failure: Throwable) {
                retireBroken(failure)
                throw failure
            }
        }
        connection.close()
        healthProbe.close()
        closed = true
        return true
    }

    private fun retireBroken(failure: Throwable) {
        stopUnknown = true
        pendingClose = connection
        runCatching(::finishBrokenClose).onFailure(failure::addSuppressed)
    }

    private fun finishBrokenClose() {
        val pending = pendingClose ?: return
        if (pending is WindowsAbortableBrokerPipe) pending.abort()
        pending.close()
        pendingClose = null
    }
}

/** Retains the next cleanup stage if an earlier stage has already completed. */
internal class WindowsPacketStartupCleanup(private val resources: List<AutoCloseable>) : AutoCloseable {
    private var next = 0

    @Synchronized
    override fun close() {
        while (next < resources.size) {
            resources[next].close()
            next++
        }
    }
}
