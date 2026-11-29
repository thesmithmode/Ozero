package ru.ozero.desktop.vpn.core

import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnel
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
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
    )

    private val lock = Any()
    private var generation = 0L
    private var activeSession: ActiveSession? = null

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
            val activeRouteLease = routeConfigurator.activate(routePlan)
            routeLease = activeRouteLease
            check(startedTunnel.isProcessAlive()) { "HEV process exited during route activation" }

            val active = ActiveSession(sessionGeneration, startedTunnel, activeRouteLease)
            activeSession = active
            state = State.ACTIVE_UNVERIFIED
            startedTunnel.processExit.whenComplete { exitCode, exitFailure ->
                onUnexpectedExit(sessionGeneration, exitCode, exitFailure)
            }
            state
        } catch (startFailure: Throwable) {
            if (activeSession?.generation == sessionGeneration) activeSession = null
            generation++
            closeAfterFailure(routeLease, tunnel, proxySession, startFailure)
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
                "HEV process exited unexpectedly with code $exitCode"
            )
            // Keep the route lease until an explicit Stop or reconnect. This keeps
            // traffic fail-closed after the tunnel process disappears.
            closeResource(session.tunnel, processFailure)
            failure = processFailure
            state = State.FAILED
        }
    }

    private fun stopLocked(): Throwable? {
        generation++
        val session = activeSession
        failure = null
        if (session == null) {
            state = State.STOPPED
            return null
        }

        state = State.STOPPING
        var stopFailure: Throwable? = null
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

        if (stopFailure == null) {
            activeSession = null
            state = State.STOPPED
        } else {
            // Keep the lease reachable so another Stop can retry route cleanup.
            activeSession = session
            state = State.FAILED
            failure = stopFailure
        }
        return stopFailure
    }

    private fun closeAfterFailure(
        routeLease: AutoCloseable?,
        tunnel: HevSocksTunnel?,
        proxySession: ProxyEngineSession?,
        startFailure: Throwable,
    ) {
        routeLease?.let { closeResource(it, startFailure) }
        if (tunnel != null) {
            closeResource(tunnel, startFailure)
        } else {
            proxySession?.let { closeResource(it, startFailure) }
        }
    }

    private fun closeResource(resource: AutoCloseable, failure: Throwable) {
        try {
            resource.close()
        } catch (closeFailure: Throwable) {
            if (closeFailure !== failure) failure.addSuppressed(closeFailure)
        }
    }
}
