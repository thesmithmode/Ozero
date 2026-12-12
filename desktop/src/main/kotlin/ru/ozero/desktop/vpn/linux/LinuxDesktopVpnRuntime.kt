package ru.ozero.desktop.vpn.linux

import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopCapabilities
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopEngine
import ru.ozero.desktop.engines.byedpi.ByeDpiDesktopSupport
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator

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
    private val privilegedProvider: HevPrivilegedProvider = LinuxHevPrivilegedProvider(),
    private val engineFactory: (String) -> DesktopProxyEngine = LinuxDesktopEngineRegistry::create,
) : AutoCloseable {
    internal var afterControllerConnect: () -> Unit = {}

    @Volatile
    private var activeEngine: DesktopProxyEngine? = null

    @Volatile
    private var selectedEngine: String? = null

    @Volatile
    private var localState: DesktopVpnController.State = DesktopVpnController.State.STOPPED

    @Volatile
    private var localFailure: Throwable? = null

    @Volatile
    private var cancelConnectRequested = false

    @Volatile
    private var startupThread: Thread? = null

    private val startupLock = Any()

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

    val tunnelInterfaceName: String
        get() = tunnelConfig.interfaceName

    val engineState: ByeDpiDesktopEngine.State?
        get() = (activeEngine as? BundledByeDpiRuntime)?.state()

    val startupCleanupComplete: Boolean
        get() = activeEngine == null && controller.state == DesktopVpnController.State.STOPPED

    fun markVerified(): Boolean = synchronized(startupLock) {
        localState == DesktopVpnController.State.ACTIVE_UNVERIFIED && activeEngine != null && controller.markVerified()
    }

    fun availableEngines(): List<LinuxDesktopEngineAvailability> = LinuxDesktopEngineRegistry.availableEngines()

    /** Call on a worker thread; returns after the helper and loopback SOCKS handshake are ready. */
    @Synchronized
    fun connect(
        engineId: String,
        configJson: String,
        bypassLan: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): DesktopVpnController.State {
        val threadWasInterruptedBeforeStartup = Thread.currentThread().isInterrupted
        check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "Linux desktop VPN runtime can only run on Linux"
        }
        stopPreviousSessionIfNeeded()
        beginStartup()
        val engine = createStartupEngine(engineId, threadWasInterruptedBeforeStartup) ?: return localState
        activeEngine = engine
        selectedEngine = engineId
        return startPreparedSession(engine, configJson, bypassLan, ipv6Enabled, threadWasInterruptedBeforeStartup)
    }

    private fun stopPreviousSessionIfNeeded() {
        if (activeEngine != null || controller.state != DesktopVpnController.State.STOPPED) {
            check(stopLocked() == DesktopVpnController.State.STOPPED) {
                "Could not stop the previous Linux desktop VPN session"
            }
        }
    }

    private fun beginStartup() {
        localFailure = null
        synchronized(startupLock) {
            cancelConnectRequested = false
            startupThread = Thread.currentThread()
            localState = DesktopVpnController.State.STARTING
        }
    }

    private fun createStartupEngine(
        engineId: String,
        threadWasInterruptedBeforeStartup: Boolean,
    ): DesktopProxyEngine? = try {
        engineFactory(engineId)
    } catch (failure: InterruptedException) {
        completeStartupFactoryFailure(
            failure,
            interrupted = true,
            threadWasInterruptedBeforeStartup = threadWasInterruptedBeforeStartup,
        )
    } catch (failure: Throwable) {
        completeStartupFactoryFailure(
            failure,
            interrupted = false,
            threadWasInterruptedBeforeStartup = threadWasInterruptedBeforeStartup,
        )
    }

    private fun completeStartupFactoryFailure(
        failure: Throwable,
        interrupted: Boolean,
        threadWasInterruptedBeforeStartup: Boolean,
    ): DesktopProxyEngine? {
        val cancelled = synchronized(startupLock) {
            startupThread = null
            val requested = cancelConnectRequested
            cancelConnectRequested = false
            if (requested && interrupted) {
                localState = DesktopVpnController.State.STOPPED
            } else {
                localFailure = failure
                localState = DesktopVpnController.State.FAILED
            }
            requested
        }
        if (cancelled) Thread.interrupted()
        restorePreexistingInterrupt(threadWasInterruptedBeforeStartup)
        if (cancelled && interrupted) return null
        throw failure
    }

    private fun startPreparedSession(
        engine: DesktopProxyEngine,
        configJson: String,
        bypassLan: Boolean,
        ipv6Enabled: Boolean,
        threadWasInterruptedBeforeStartup: Boolean,
    ): DesktopVpnController.State {
        return try {
            if (cancelStartupBeforeControllerConnect()) {
                return stopLocked()
            }
            val activeTunnelConfig = if (ipv6Enabled) tunnelConfig else tunnelConfig.copy(ipv6Address = null)
            val routePlan = DesktopRoutePlanFactory.create(
                activeTunnelConfig,
                upstreamHosts = emptyList(),
                bypassLan = bypassLan,
                ipv6Enabled = ipv6Enabled,
            )
            controller.connect(
                engine = engine,
                configJson = configJson,
                tunnelConfig = activeTunnelConfig,
                routePlan = routePlan,
                privilegedProvider = privilegedProvider,
            )
            afterControllerConnect()
            if (publishStartupStateOrCancel()) {
                return stopLocked()
            }
            localState
        } catch (startFailure: Throwable) {
            recoverStartupFailure(startFailure, engine)
        } finally {
            finishStartup(threadWasInterruptedBeforeStartup)
        }
    }

    private fun cancelStartupBeforeControllerConnect(): Boolean = synchronized(startupLock) {
        if (!cancelConnectRequested) return@synchronized false
        localState = DesktopVpnController.State.STOPPING
        Thread.interrupted()
        true
    }

    private fun publishStartupStateOrCancel(): Boolean = synchronized(startupLock) {
        if (cancelConnectRequested) {
            localState = DesktopVpnController.State.STOPPING
            Thread.interrupted()
            true
        } else {
            localState = controller.state
            false
        }
    }

    private fun recoverStartupFailure(startFailure: Throwable, engine: DesktopProxyEngine): DesktopVpnController.State {
        val cancelled = synchronized(startupLock) {
            localState = DesktopVpnController.State.STOPPING
            cancelConnectRequested
        }
        if (cancelled) Thread.interrupted()
        localFailure = startFailure
        val cleanupState = runCatching { controller.stop() }.getOrElse { cleanupFailure ->
            if (cleanupFailure !== startFailure) startFailure.addSuppressed(cleanupFailure)
            DesktopVpnController.State.FAILED
        }
        if (cleanupState == DesktopVpnController.State.STOPPED) closeFailedStartupEngine(engine, startFailure)
        if (cancelled && cleanupState == DesktopVpnController.State.STOPPED && activeEngine == null) {
            localFailure = null
            localState = DesktopVpnController.State.STOPPED
            return localState
        }
        localState = DesktopVpnController.State.FAILED
        throw startFailure
    }

    private fun closeFailedStartupEngine(engine: DesktopProxyEngine, startFailure: Throwable) {
        try {
            (engine as? AutoCloseable)?.close()
            activeEngine = null
            selectedEngine = null
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== startFailure) startFailure.addSuppressed(cleanupFailure)
        }
    }

    private fun finishStartup(threadWasInterruptedBeforeStartup: Boolean) {
        synchronized(startupLock) {
            startupThread = null
            if (cancelConnectRequested) Thread.interrupted()
            cancelConnectRequested = false
        }
        restorePreexistingInterrupt(threadWasInterruptedBeforeStartup)
    }

    private fun restorePreexistingInterrupt(threadWasInterruptedBeforeStartup: Boolean) {
        if (threadWasInterruptedBeforeStartup) Thread.currentThread().interrupt()
    }

    fun cancelConnect(): Boolean {
        synchronized(startupLock) {
            if (localState != DesktopVpnController.State.STARTING) return false
            cancelConnectRequested = true
            startupThread?.interrupt()
        }
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("hev", "byedpi", "routes"))
        return true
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
        synchronized(startupLock) { localState = DesktopVpnController.State.STOPPING }
        val controllerState = controller.stop()
        if (controllerState != DesktopVpnController.State.STOPPED) {
            localState = DesktopVpnController.State.FAILED
            localFailure = controller.failure
            return localState
        }

        try {
            (activeEngine as? AutoCloseable)?.close()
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
