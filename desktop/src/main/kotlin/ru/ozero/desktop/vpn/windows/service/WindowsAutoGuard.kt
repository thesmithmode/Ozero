package ru.ozero.desktop.vpn.windows.service

import java.util.UUID

internal interface WindowsAutoGuardBroker {
    fun transfer(id: UUID)
    fun stopHev(id: UUID)
    fun stopGuard(id: UUID)
}

internal class WindowsAutoGuard(private val broker: WindowsAutoGuardBroker) : AutoCloseable {
    private var active: UUID? = null
    private var token: UUID? = null
    private var pending: UUID? = null
    private var transferPending: UUID? = null
    private var issued = false
    private var preserveOnClose = false
    private var stopping = false
    private var closed = false

    val guarded: Boolean get() = token != null && pending == null && transferPending == null

    fun requireActive() {
        check(!closed && pending == null && transferPending == null && !stopping) {
            "Windows Auto protection is unavailable"
        }
    }

    /** A guard token only exists in the broker instance that created it. */
    fun requireBrokerGuard() {
        requireActive()
        token?.let(broker::transfer)
    }

    fun beginStart(id: UUID): UUID? {
        requireActive()
        check(active == null && id != token) { "Windows Auto protection already owns a tunnel" }
        pending = id
        issued = false
        return token
    }

    fun requestIssued(id: UUID) {
        check(pending == id)
        issued = true
    }

    fun started(id: UUID) {
        check(pending == id)
        preserveOnClose = token != null
        token = null
        pending = null
        active = id
    }

    fun startFailed(id: UUID) {
        check(pending == id || active == id)
        if (pending == id && !issued) pending = null
    }

    fun transfer() {
        check(!closed && pending == null && !stopping) { "Windows Auto protection is unavailable" }
        val id = checkNotNull(active) { "Windows Auto tunnel is not active" }
        check(transferPending == null || transferPending == id)
        transferPending = id
        broker.transfer(id)
        active = null
        token = id
        transferPending = null
    }

    fun closeHev(id: UUID) {
        if (active != id) return
        if (preserveOnClose && !stopping) {
            transfer()
        } else {
            broker.stopHev(id)
            active = null
        }
    }

    fun prepareStop() {
        stopping = true
    }

    override fun close() {
        if (closed) return
        stopping = true
        pending?.let {
            broker.stopHev(it)
            pending = null
        }
        active?.let {
            broker.stopHev(it)
            active = null
        }
        transferPending?.let {
            broker.stopGuard(it)
            transferPending = null
        }
        token?.let {
            broker.stopGuard(it)
            token = null
        }
        closed = true
    }
}
