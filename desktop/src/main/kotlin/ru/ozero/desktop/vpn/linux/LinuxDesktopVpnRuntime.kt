package ru.ozero.desktop.vpn.linux

import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEngine
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurator

data class LinuxDesktopEngineAvailability(
    val id: String,
    val available: Boolean,
    val reason: String,
)

/** Linux desktop engine registrations used by the VPN lifecycle. */
object LinuxDesktopEngineRegistry {
    const val BYEDPI_ID = "byedpi"

    fun availableEngines(): List<LinuxDesktopEngineAvailability> =
        listOf(availability(BYEDPI_ID))

    fun availability(engineId: String): LinuxDesktopEngineAvailability {
        if (engineId != BYEDPI_ID) {
            return LinuxDesktopEngineAvailability(engineId, false, "Unsupported Linux desktop VPN engine")
        }
        if (!isLinux()) {
            return LinuxDesktopEngineAvailability(BYEDPI_ID, false, "ByeDPI full-tunnel runtime is Linux-only")
        }
        val capabilities = ByeDpiDesktopSupport.currentCapabilities()
        return LinuxDesktopEngineAvailability(
            id = BYEDPI_ID,
            available = capabilities.availableForFullTunnel,
            reason = capabilities.reason,
        )
    }

    fun create(engineId: String): BundledByeDpiRuntime {
        require(engineId == BYEDPI_ID) { "Unsupported Linux desktop VPN engine" }
        check(isLinux()) { "ByeDPI full-tunnel runtime is Linux-only" }
        val capabilities: ByeDpiDesktopCapabilities = ByeDpiDesktopSupport.currentCapabilities()
        check(capabilities.availableForFullTunnel) { capabilities.reason }
        return BundledByeDpiRuntime()
    }

    private fun isLinux(): Boolean =
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
}

/** Owns Linux ByeDPI, HEV, and route leases as one selectable VPN runtime. */
class LinuxDesktopVpnRuntime(
    private val controller: DesktopVpnController = DesktopVpnController(PlatformRouteConfigurator()),
    private val tunnelConfig: HevSocksTunnelConfig = HevSocksTunnelConfig(),
    private val privilegedProvider: LinuxHevPrivilegedProvider = LinuxHevPrivilegedProvider(),
) : AutoCloseable {
    @Volatile
    private var activeEngine: BundledByeDpiRuntime? = null

    @Volatile
    private var selectedEngine: String? = null

    @Volatile
    private var localState: DesktopVpnController.State = DesktopVpnController.State.STOPPED

    @Volatile
    private var localFailure: Throwable? = null

    val state: DesktopVpnController.State
        get() = if (activeEngine != null && localState == DesktopVpnController.State.ACTIVE_UNVERIFIED) {
            controller.state
        } else {
            localState
        }

    val failure: Throwable?
        get() = localFailure ?: controller.failure

    val selectedEngineId: String?
        get() = selectedEngine

    val engineState: ByeDpiDesktopEngine.State?
        get() = activeEngine?.state()

    fun availableEngines(): List<LinuxDesktopEngineAvailability> = LinuxDesktopEngineRegistry.availableEngines()

    /** Call on a worker thread; returns after the helper and loopback SOCKS handshake are ready. */
    @Synchronized
    fun connect(engineId: String, configJson: String): DesktopVpnController.State {
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux desktop VPN runtime can only run on Linux"
        }
        if (activeEngine != null || controller.state != DesktopVpnController.State.STOPPED) {
            check(stopLocked() == DesktopVpnController.State.STOPPED) {
                "Could not stop the previous Linux desktop VPN session"
            }
        }

        localState = DesktopVpnController.State.STARTING
        localFailure = null
        val engine = try {
            LinuxDesktopEngineRegistry.create(engineId)
        } catch (failure: Throwable) {
            localState = DesktopVpnController.State.FAILED
            localFailure = failure
            throw failure
        }
        activeEngine = engine
        selectedEngine = engineId

        return try {
            val routePlan = DesktopRoutePlanFactory.create(tunnelConfig, upstreamHosts = emptyList())
            controller.connect(
                engine = engine,
                configJson = configJson,
                tunnelConfig = tunnelConfig,
                routePlan = routePlan,
                privilegedProvider = privilegedProvider,
            )
            localState = controller.state
            localState
        } catch (startFailure: Throwable) {
            localFailure = startFailure
            val cleanupState = runCatching { controller.stop() }.getOrElse { cleanupFailure ->
                if (cleanupFailure !== startFailure) startFailure.addSuppressed(cleanupFailure)
                DesktopVpnController.State.FAILED
            }
            if (cleanupState == DesktopVpnController.State.STOPPED) {
                try {
                    engine.close()
                    activeEngine = null
                    selectedEngine = null
                } catch (cleanupFailure: Throwable) {
                    if (cleanupFailure !== startFailure) startFailure.addSuppressed(cleanupFailure)
                }
            }
            localState = DesktopVpnController.State.FAILED
            throw startFailure
        }
    }

    @Synchronized
    fun connectWithOutcome(engineId: String, configJson: String): DesktopEngineStartOutcome = try {
        val connectedState = connect(engineId, configJson)
        if (connectedState == DesktopVpnController.State.ACTIVE_UNVERIFIED) {
            DesktopEngineStartOutcome.Started
        } else {
            DesktopEngineStartOutcome.Failed(cleanupComplete = false)
        }
    } catch (failure: Throwable) {
        val cleanupComplete = activeEngine == null && controller.state == DesktopVpnController.State.STOPPED
        if (cleanupComplete) localState = DesktopVpnController.State.STOPPED
        DesktopEngineStartOutcome.Failed(
            cleanupComplete = cleanupComplete,
            message = failure.message.orEmpty(),
        )
    }

    @Synchronized
    fun stop(): DesktopVpnController.State = stopLocked()

    override fun close() {
        val stopped = stop()
        check(stopped == DesktopVpnController.State.STOPPED) {
            "Could not stop the Linux desktop VPN runtime"
        }
    }

    private fun stopLocked(): DesktopVpnController.State {
        val controllerState = controller.stop()
        if (controllerState != DesktopVpnController.State.STOPPED) {
            localState = DesktopVpnController.State.FAILED
            localFailure = controller.failure
            return localState
        }

        try {
            activeEngine?.close()
        } catch (cleanupFailure: Throwable) {
            localState = DesktopVpnController.State.FAILED
            localFailure = cleanupFailure
            return localState
        }
        activeEngine = null
        selectedEngine = null
        localState = DesktopVpnController.State.STOPPED
        localFailure = null
        return localState
    }
}
