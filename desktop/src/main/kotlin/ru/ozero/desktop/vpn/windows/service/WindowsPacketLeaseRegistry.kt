package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

/** Only these fixed adapters may be created through the packet tunnel operation. */
internal enum class WindowsPacketTunnelKind { FPTN, URNETWORK }

internal fun interface WindowsPacketTunnelBackend {
    /** Starts a listener without waiting for a data client; the lease owns all cleanup. */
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
        var retiring: Boolean = false,
    )

    private var active: Lease? = null
    private var starting = false
    private var startingCaller: WindowsPipeCaller? = null
    private var disconnectedDuringStart = false

    fun start(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsPacketTunnelKind) {
        caller.requireInteractiveLocal()
        synchronized(this) {
            check(active == null && !starting) { "A Windows packet tunnel is already owned" }
            starting = true
            startingCaller = caller
            disconnectedDuringStart = false
        }
        try {
            val resource = backend.start(caller, leaseId, kind)
            val disconnected = synchronized(this) {
                active = Lease(caller, leaseId, resource, disconnected = disconnectedDuringStart)
                disconnectedDuringStart
            }
            if (disconnected) {
                retryDisconnected()
                throw IllegalStateException("Packet tunnel owner disconnected during startup")
            }
        } catch (failure: WindowsPacketStartFailure) {
            synchronized(this) {
                active = Lease(caller, leaseId, failure.retained, ready = false, disconnected = disconnectedDuringStart)
            }
            throw failure
        } finally {
            synchronized(this) {
                starting = false
                startingCaller = null
            }
        }
    }

    @Synchronized
    fun requireOwner(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        val lease = checkNotNull(active) { "No Windows packet tunnel is owned" }
        val available = lease.ready && !lease.disconnected && !lease.retiring
        val sameOwner = lease.caller == caller && lease.id == leaseId
        require(available && sameOwner) {
            "Packet tunnel does not belong to this control-pipe process"
        }
    }

    @Synchronized
    fun requireCompatibleOwner(caller: WindowsPipeCaller) {
        check(!starting) { "Packet tunnel startup is still in progress" }
        active?.let { lease ->
            require(lease.ready && !lease.disconnected && !lease.retiring && lease.caller == caller) {
                "The active packet tunnel belongs to a different or retiring process"
            }
        }
    }

    @Synchronized
    fun requireNoActivePacketTunnel() {
        check(active == null && !starting) { "A Windows packet tunnel is already owned" }
    }

    @Synchronized
    fun markDisconnected(caller: WindowsPipeCaller) {
        active?.takeIf { it.caller == caller }?.disconnected = true
        if (startingCaller == caller) disconnectedDuringStart = true
    }

    fun stop(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        val lease = synchronized(this) {
            val current = active ?: run {
                check(!starting) { "Packet tunnel startup is still in progress" }
                return
            }
            require(current.caller == caller && current.id == leaseId) { "Packet tunnel lease ownership mismatch" }
            claimClose(current)
        }
        close(lease)
    }

    fun disconnect(caller: WindowsPipeCaller) {
        val lease = synchronized(this) {
            val current = active ?: run {
                if (startingCaller == caller) disconnectedDuringStart = true
                return
            }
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
        val lease = synchronized(this) {
            check(!starting) { "Packet tunnel startup is still in progress" }
            active?.let(::claimClose)
        } ?: return
        close(lease)
    }

    private fun claimClose(lease: Lease): Lease {
        check(!lease.closing) { "Packet tunnel cleanup is already in progress" }
        lease.closing = true
        lease.retiring = true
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
