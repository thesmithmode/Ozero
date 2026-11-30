package ru.ozero.desktop.vpn.core

import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnel
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

class DesktopVpnController(
    private val routeConfigurator: RouteConfigurator = PlatformRouteConfigurator(),
) : AutoCloseable {
    enum class State {
        STOPPED,
        STARTING,
        ACTIVE_UNVERIFIED,
        STOPPING,
        FAILED,
    }

    private data class ActiveSession(
        val generation: Long,
        val tunnel: HevSocksTunnel,
        val routeLease: AutoCloseable,
        val stopTunnelBeforeRouteLease: Boolean,
    )

    private val lock = Any()
    private var generation = 0L
    private var activeSession: ActiveSession? = null
    private var pendingCleanup = mutableListOf<AutoCloseable>()

    @Volatile
    var state: State = State.STOPPED
        private set

    @Volatile
    var failure: Throwable? = null
        private set

    fun connect(
        engine: DesktopProxyEngine,
        configJson: String,
        tunnelConfig: HevSocksTunnelConfig,
        routePlan: RoutePlan,
        privilegedProvider: HevPrivilegedProvider,
        stopTunnelBeforeRouteLease: Boolean = false,
    ): State = synchronized(lock) {
        require(routePlan.interfaceName == tunnelConfig.interfaceName) {
            "Route plan interface must match the HEV tunnel interface"
        }
        require(routePlan.mtu == tunnelConfig.mtu) {
            "Route plan MTU must match the HEV tunnel MTU"
        }
        val previousFailure = stopLocked()
        if (previousFailure != null) {
            throw IllegalStateException("Could not stop the previous desktop VPN session", previousFailure)
        }

        val sessionGeneration = ++generation
        state = State.STARTING
        failure = null

        var proxySession: ProxyEngineSession? = null
        var tunnel: HevSocksTunnel? = null
        var routeLease: AutoCloseable? = null

        try {
            val startedProxy = engine.start(configJson)
            proxySession = startedProxy
            val startedTunnel = HevSocksTunnel.start(startedProxy, privilegedProvider, tunnelConfig)
            tunnel = startedTunnel
            proxySession = null
            check(startedTunnel.isProcessAlive()) { "HEV process exited before route activation" }
            check(startedTunnel.isEngineAlive()) { "Proxy engine exited before route activation" }
            val activeRouteLease = routeConfigurator.activate(routePlan)
            routeLease = activeRouteLease
            check(startedTunnel.isProcessAlive()) { "HEV process exited during route activation" }
            check(startedTunnel.isEngineAlive()) { "Proxy engine exited during route activation" }

            val active = ActiveSession(
                sessionGeneration,
                startedTunnel,
                activeRouteLease,
                stopTunnelBeforeRouteLease,
            )
            activeSession = active
            state = State.ACTIVE_UNVERIFIED
            startedTunnel.processExit.whenComplete { exitCode, exitFailure ->
                onUnexpectedExit(sessionGeneration, "HEV", exitCode, exitFailure)
            }
            startedTunnel.engineExit?.whenComplete { exitCode, exitFailure ->
                onUnexpectedExit(sessionGeneration, "Proxy engine", exitCode, exitFailure)
            }
            state
        } catch (startFailure: Throwable) {
            if (activeSession?.generation == sessionGeneration) activeSession = null
            generation++
            val failedRouteLease = routeLease ?: (startFailure as? RouteConfigurationException)?.pendingCleanup
            pendingCleanup += closeAfterFailure(
                failedRouteLease,
                tunnel,
                proxySession,
                stopTunnelBeforeRouteLease,
                startFailure,
            )
            state = State.FAILED
            failure = startFailure
            throw startFailure
        }
    }

    fun stop(): State = synchronized(lock) {
        stopLocked()?.let { failure = it }
        state
    }

    override fun close() {
        stop()
    }

    private fun onUnexpectedExit(
        sessionGeneration: Long,
        component: String,
        exitCode: Int?,
        exitFailure: Throwable?,
    ) {
        synchronized(lock) {
            val session = activeSession
            if (session == null || session.generation != sessionGeneration || state != State.ACTIVE_UNVERIFIED) {
                return
            }
            state = State.STOPPING

            val processFailure = exitFailure ?: IllegalStateException(
                "$component process exited unexpectedly with code $exitCode"
            )
            // Keep the route lease until an explicit Stop or reconnect. This keeps
            // traffic fail-closed after the tunnel process disappears. Keep the
            // handle reachable too, so Stop can clean up a stale privileged lease.
            failure = processFailure
            state = State.FAILED
        }
    }

    private fun stopLocked(): Throwable? {
        generation++
        val session = activeSession
        failure = null
        if (session == null && pendingCleanup.isEmpty()) {
            state = State.STOPPED
            return null
        }

        state = State.STOPPING
        var stopFailure: Throwable? = null
        if (session != null) {
            if (session.stopTunnelBeforeRouteLease) {
                try {
                    session.tunnel.close()
                } catch (error: Throwable) {
                    stopFailure = error
                }
                if (stopFailure == null) {
                    try {
                        session.routeLease.close()
                    } catch (error: Throwable) {
                        stopFailure = error
                    }
                }
            } else {
                try {
                    session.routeLease.close()
                } catch (error: Throwable) {
                    stopFailure = error
                }
                try {
                    session.tunnel.close()
                } catch (error: Throwable) {
                    val previous = stopFailure
                    if (previous == null) stopFailure = error else previous.addSuppressed(error)
                }
            }
        }

        val stillPending = mutableListOf<AutoCloseable>()
        val cleanupCause = stopFailure ?: IllegalStateException("Could not retry failed desktop VPN cleanup")
        pendingCleanup.forEach { resource ->
            try {
                resource.close()
            } catch (error: Throwable) {
                stillPending += resource
                if (error !== cleanupCause) cleanupCause.addSuppressed(error)
                if (stopFailure == null) stopFailure = cleanupCause
            }
        }
        pendingCleanup = stillPending

        if (stopFailure == null && pendingCleanup.isEmpty()) {
            activeSession = null
            state = State.STOPPED
        } else {
            // Keep the lease reachable so another Stop can retry route cleanup.
            if (session != null) activeSession = session
            state = State.FAILED
            failure = stopFailure
        }
        return stopFailure
    }

    private fun closeAfterFailure(
        routeLease: AutoCloseable?,
        tunnel: HevSocksTunnel?,
        proxySession: ProxyEngineSession?,
        stopTunnelBeforeRouteLease: Boolean,
        startFailure: Throwable,
    ): List<AutoCloseable> {
        if (stopTunnelBeforeRouteLease) {
            val resources = buildList {
                when {
                    tunnel != null -> add(tunnel)
                    proxySession != null -> add(proxySession)
                }
                routeLease?.let(::add)
            }
            if (resources.isEmpty()) return emptyList()
            val orderedCleanup = OrderedResourceCleanup(resources)
            return if (closeResource(orderedCleanup, startFailure)) emptyList() else listOf(orderedCleanup)
        }

        val retry = mutableListOf<AutoCloseable>()
        routeLease?.let { if (!closeResource(it, startFailure)) retry += it }
        if (tunnel != null) {
            if (!closeResource(tunnel, startFailure)) retry += tunnel
        } else {
            proxySession?.let { if (!closeResource(it, startFailure)) retry += it }
        }
        return retry
    }

    private fun closeResource(resource: AutoCloseable, failure: Throwable): Boolean {
        try {
            resource.close()
            return true
        } catch (closeFailure: Throwable) {
            if (closeFailure !== failure) failure.addSuppressed(closeFailure)
            return false
        }
    }

    /** Retries dependent cleanup in order; later resources stay live until earlier ones close. */
    private class OrderedResourceCleanup(
        private val resources: List<AutoCloseable>,
    ) : AutoCloseable {
        private var nextResource = 0

        @Synchronized
        override fun close() {
            while (nextResource < resources.size) {
                resources[nextResource].close()
                nextResource++
            }
        }
    }
}
