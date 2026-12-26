package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

/** Only these fixed adapters may be created through the packet tunnel operation. */
internal enum class WindowsPacketTunnelKind { FPTN, URNETWORK }

internal fun interface WindowsPacketTunnelBackend {
    /** A returned lease owns the device, data listener and all of their cleanup. */
    fun start(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsPacketTunnelKind): AutoCloseable
}

/** A startup error can retain an incompletely cleaned resource for a later retry. */
internal class WindowsPacketStartFailure(
    val retained: AutoCloseable,
    cause: Throwable,
) : IllegalStateException("Packet tunnel startup cleanup is incomplete", cause)

/**
 * Keeps packet device ownership independent of route ownership while binding it to the same
 * authenticated control-pipe process. An incomplete cleanup blocks all subsequent starts.
 */
internal class WindowsPacketLeaseRegistry(private val backend: WindowsPacketTunnelBackend) {
    private data class Lease(
        val caller: WindowsPipeCaller,
        val id: UUID,
        val resource: AutoCloseable,
        val ready: Boolean = true,
        var disconnected: Boolean = false,
        var closing: Boolean = false,
    )

    private var active: Lease? = null

    @Synchronized
    fun start(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsPacketTunnelKind) {
        caller.requireInteractiveLocal()
        check(active == null) { "A Windows packet tunnel is already owned" }
        try {
            active = Lease(caller, leaseId, backend.start(caller, leaseId, kind))
        } catch (failure: WindowsPacketStartFailure) {
            active = Lease(caller, leaseId, failure.retained, ready = false)
            throw failure
        }
    }

    @Synchronized
    fun requireOwner(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        val lease = checkNotNull(active) { "No Windows packet tunnel is owned" }
        require(lease.ready && !lease.disconnected && !lease.closing && lease.caller == caller && lease.id == leaseId) {
            "Packet tunnel does not belong to this control-pipe process"
        }
    }

    fun stop(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        val lease = synchronized(this) {
            val current = active ?: return
            require(current.caller == caller && current.id == leaseId) { "Packet tunnel lease ownership mismatch" }
            claimClose(current)
        }
        close(lease)
    }

    fun disconnect(caller: WindowsPipeCaller) {
        val lease = synchronized(this) {
            val current = active ?: return
            if (current.caller != caller) return
            current.disconnected = true
            claimClose(current)
        }
        close(lease)
    }

    fun retryDisconnected() {
        val lease = synchronized(this) { active?.takeIf { it.disconnected }?.let(::claimClose) } ?: return
        close(lease)
    }

    fun shutdown() {
        val lease = synchronized(this) { active?.let(::claimClose) } ?: return
        close(lease)
    }

    private fun claimClose(lease: Lease): Lease {
        check(!lease.closing) { "Packet tunnel cleanup is already in progress" }
        lease.closing = true
        return lease
    }

    private fun close(lease: Lease) {
        try {
            lease.resource.close()
            synchronized(this) { if (active === lease) active = null }
        } catch (failure: Throwable) {
            synchronized(this) { lease.closing = false }
            throw failure
        }
    }
}
