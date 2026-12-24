package ru.ozero.desktop.vpn.core

import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevRuntimeIdentity
import ru.ozero.desktop.vpn.forwarder.HevRuntimeResolver
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnel
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan

internal interface DesktopProxyRuntimeController {
    val currentState: DesktopVpnController.State
    val currentFailure: Throwable? get() = null

    fun markVerified(): Boolean

    fun connect(
        engine: DesktopProxyEngine,
        configJson: String,
        tunnelConfig: HevSocksTunnelConfig,
        routePlan: RoutePlan,
        privilegedProvider: HevPrivilegedProvider,
    ): DesktopVpnController.State

    fun stop(): DesktopVpnController.State
}

class DesktopVpnController internal constructor(
    private val routeConfigurator: RouteConfigurator,
    private val runtimeIdentityProvider: () -> HevRuntimeIdentity,
) : AutoCloseable {
    constructor(routeConfigurator: RouteConfigurator = PlatformRouteConfigurator()) :
        this(routeConfigurator, HevRuntimeResolver::current)

    enum class State {
        STOPPED,
        STARTING,
        ACTIVE_UNVERIFIED,
        VERIFIED,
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
            val startedTunnel = HevSocksTunnel.startWithRuntime(
                startedProxy,
                privilegedProvider,
                tunnelConfig,
                routePlan,
                runtimeIdentityProvider,
            )
            tunnel = startedTunnel
            proxySession = null
            check(startedTunnel.isProcessAlive()) { "HEV process exited before route activation" }
            check(startedTunnel.isEngineAlive()) { "Proxy engine exited before route activation" }
            val activeRouteLease = if (startedTunnel.ownsRoutePlan) {
                AutoCloseable {}
            } else {
                routeConfigurator.activate(routePlan)
            }
            routeLease = activeRouteLease
            check(startedTunnel.isProcessAlive()) { "HEV process exited during route activation" }
            check(startedTunnel.isEngineAlive()) { "Proxy engine exited during route activation" }

            val active = ActiveSession(
                sessionGeneration,
                startedTunnel,
                activeRouteLease,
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

    fun markVerified(): Boolean = synchronized(lock) {
        val tunnel = activeSession?.tunnel ?: return@synchronized false
        if (state != State.ACTIVE_UNVERIFIED || !tunnel.isProcessAlive() || !tunnel.isEngineAlive()) {
            return@synchronized false
        }
        state = State.VERIFIED
        true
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
            if (session == null || session.generation != sessionGeneration || !state.isActive()) {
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
            var tunnelStopped = false
            // Keep the route lease until the tunnel process has stopped to avoid a physical-route window.
            try {
                session.tunnel.close()
                tunnelStopped = true
            } catch (error: Throwable) {
                stopFailure = error
            }
            if (tunnelStopped) {
                try {
                    session.routeLease.close()
                } catch (error: Throwable) {
                    stopFailure = error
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

    private fun State.isActive(): Boolean = this == State.ACTIVE_UNVERIFIED || this == State.VERIFIED

    private fun closeAfterFailure(
        routeLease: AutoCloseable?,
        tunnel: HevSocksTunnel?,
        proxySession: ProxyEngineSession?,
        startFailure: Throwable,
    ): List<AutoCloseable> {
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
