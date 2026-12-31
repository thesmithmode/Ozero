package ru.ozero.desktop

import kotlinx.coroutines.CoroutineScope
import ru.ozero.enginescore.NetworkChangeBatch
import ru.ozero.desktop.engines.singbox.DesktopManualProxyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.settings.DesktopSubscriptionSession
import ru.ozero.desktop.settings.VerifiedSubscriptionSession
import ru.ozero.desktop.vpn.core.DesktopVpnController.State
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

internal interface DesktopManualProxyService : AutoCloseable {
    fun start(profile: SingboxDesktopProfile): Int
    fun recheck(): Boolean
    fun cancelStart()
}

/** Owns only the application's loopback listener and its upstream helper. */
internal class DesktopManualProxyOwner(
    private val create: () -> DesktopManualProxyService = { DesktopManualProxyRuntime() },
) {
    data class Snapshot(val state: State, val endpoint: SocksEndpoint?)

    private val lock = Any()
    private var service: DesktopManualProxyService? = null
    private var state = State.STOPPED
    private var session: VerifiedSubscriptionSession? = null
    private var endpoint: SocksEndpoint? = null
        set(value) {
            session?.invalidate()
            session = value?.let { VerifiedSubscriptionSession(it.port) }
            field = value
        }
    private var cancelled = false
    private var checking: Any? = null
    private var revision = 0L

    fun subscriptionSession(): DesktopSubscriptionSession? = synchronized(lock) { session }

    fun snapshot(): Snapshot = synchronized(lock) { Snapshot(state, endpoint) }

    fun start(profile: SingboxDesktopProfile, publish: () -> Boolean = { true }): Boolean {
        val (current, generation) = synchronized(lock) {
            check(service == null && state == State.STOPPED)
            val created = create()
            service = created
            state = State.STARTING
            cancelled = false
            revision++
            created to revision
        }
        try {
            val port = current.start(profile)
            synchronized(lock) {
                if (!cancelled && revision == generation && publish()) {
                    this.port = port
                    endpoint = SocksEndpoint("127.0.0.1", port)
                    state = State.VERIFIED
                    return true
                }
            }
        } catch (failure: java.util.concurrent.CancellationException) {
            stopAfterStart(current)
            if (synchronized(lock) { cancelled && state == State.STOPPED }) return false
            throw failure
        } catch (failure: Throwable) {
            stopAfterStart(current)
            throw failure
        }
        stopAfterStart(current)
        return false
    }

    fun cancelStart(): Boolean {
        val current = synchronized(lock) {
            if (state != State.STARTING) return false
            cancelled = true
            service
        }
        current?.cancelStart()
        return true
    }

    private fun stopAfterStart(current: DesktopManualProxyService) {
        synchronized(lock) { if (service === current) state = State.STOPPING }
        closeCurrent(current)
    }

    fun stop(): Boolean {
        val (current, starting) = synchronized(lock) {
            endpoint = null
            revision++
            checking = null
            val active = service ?: run {
                state = State.STOPPED
                return true
            }
            if (state == State.STARTING) {
                cancelled = true
                active to true
            } else {
                if (state == State.STOPPING) return false
                state = State.STOPPING
                active to false
            }
        }
        if (starting) {
            current.cancelStart()
            return false
        }
        return closeCurrent(current)
    }

    private fun closeCurrent(current: DesktopManualProxyService): Boolean {
        val closed = runCatching { current.close() }.isSuccess
        synchronized(lock) {
            if (service === current) {
                if (closed) service = null
                endpoint = null
                state = if (closed) State.STOPPED else State.FAILED
            }
        }
        return closed
    }

    fun networkChanged(accept: () -> Boolean = { true }) = synchronized(lock) {
        if (!accept()) return@synchronized
        if (state == State.STARTING) {
            revision++
        } else if (state == State.VERIFIED || state == State.ACTIVE_UNVERIFIED) {
            endpoint = null
            state = State.ACTIVE_UNVERIFIED
            revision++
        }
    }

    fun recheck(expectedState: State? = null): Boolean {
        val token = Any()
        val (current, generation) = synchronized(lock) {
            val active = service ?: return false
            if (expectedState != null && state != expectedState) return false
            if (checking != null || state !in setOf(State.VERIFIED, State.ACTIVE_UNVERIFIED)) return false
            checking = token
            endpoint = null
            state = State.ACTIVE_UNVERIFIED
            active to revision
        }
        var checkedRevision = generation
        while (true) {
            val valid = runCatching { current.recheck() }.getOrDefault(false)
            synchronized(lock) {
                if (checking !== token || service !== current || state != State.ACTIVE_UNVERIFIED) return false
                if (revision != checkedRevision) {
                    // The listener has queued the new route. Only direct callers retry inline.
                    if (expectedState != null) {
                        checking = null
                        return false
                    }
                    checkedRevision = revision
                } else {
                    checking = null
                    if (valid) {
                        endpoint = SocksEndpoint("127.0.0.1", port)
                        state = State.VERIFIED
                    } else {
                        state = State.FAILED
                    }
                    return valid
                }
            }
        }
    }

    private var port = 0
}

internal class DesktopManualProxyNetworkChanges(
    scope: CoroutineScope,
    private val owner: DesktopManualProxyOwner,
    publish: suspend () -> Unit,
) : AutoCloseable {
    private val batch = NetworkChangeBatch(scope) {
        if (!owner.recheck(State.ACTIVE_UNVERIFIED)) schedulePending()
        publish()
    }

    init {
        schedulePending()
    }

    // The previous listener may have been cancelled, or the timer may still own the check.
    private fun schedulePending() {
        if (owner.snapshot().state == State.ACTIVE_UNVERIFIED) batch.offer()
    }

    fun changed() {
        owner.networkChanged(batch::offer)
    }

    // A timer tick must not bypass a pending network batch.
    fun periodicRecheck(): Boolean = owner.recheck(State.VERIFIED)

    override fun close() = batch.close()
}

internal fun desktopManualProxyAllowed(
    engineId: String?,
    requireChain: Boolean,
    chainEnabled: Boolean,
    hasChain: Boolean,
): Boolean =
    engineId == DesktopEngineOption.SINGBOX.name && !requireChain && !chainEnabled && !hasChain
