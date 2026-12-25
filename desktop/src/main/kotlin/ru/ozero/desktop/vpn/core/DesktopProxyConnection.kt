package ru.ozero.desktop.vpn.core

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.forwarder.HevPrivilegedProvider
import ru.ozero.desktop.vpn.forwarder.HevSocksTunnelConfig
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint
import ru.ozero.desktop.vpn.linux.LinuxHevPrivilegedProvider
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.routing.DesktopRoutePlanFactory
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsHevPrivilegedProvider

/**
 * Owns the shared desktop lifecycle for engines that expose a local SOCKS endpoint.
 * The engine stays unconnected until its SOCKS endpoint, HEV packet tunnel, and system
 * route lease have all become ready.
 */
class DesktopProxyConnection internal constructor(
    private val controller: DesktopProxyRuntimeController,
    private val tunnelConfig: HevSocksTunnelConfig = HevSocksTunnelConfig(),
    private val privilegedProvider: HevPrivilegedProvider = currentPrivilegedProvider(),
) : AutoCloseable {
    private enum class Operation { CONNECT, DISCONNECT }

    data class Snapshot(
        val state: DesktopVpnController.State,
        val operationPending: Boolean,
        val disconnecting: Boolean,
        val engineId: String?,
        val errorMessage: String?,
        val liveEngineIds: List<String> = emptyList(),
        val diagnosticFailure: Throwable? = null,
        val activeProxyEndpoint: SocksEndpoint? = null,
        /** Changes when route-bound evidence changes, even if the state remains verified. */
        val policyProofGeneration: Long = 0,
        /** Failed attempt that has released every resource; its name is for logs, not controls. */
        val diagnosticEngineId: String? = null,
        /** Targets reserved during startup or still owned for cleanup, including failed targets. */
        val reservedEngineIds: List<String> = emptyList(),
    )

    sealed interface StartOutcome {
        data object Started : StartOutcome
        data object Rejected : StartOutcome
        data object Cancelled : StartOutcome
        data class Failed(
            val message: String,
            val cleanupComplete: Boolean,
            val failure: Throwable? = null,
        ) : StartOutcome
    }

    constructor(
        controller: DesktopVpnController = DesktopVpnController(PlatformRouteConfigurator()),
        tunnelConfig: HevSocksTunnelConfig = HevSocksTunnelConfig(),
        privilegedProvider: HevPrivilegedProvider = currentPrivilegedProvider(),
    ) : this(DesktopVpnControllerAdapter(controller), tunnelConfig, privilegedProvider)

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-proxy-vpn").apply { isDaemon = true }
    }

    @Volatile
    private var operation: Operation? = null

    @Volatile
    private var activeEngine: DesktopProxyEngine? = null

    @Volatile
    private var errorMessage: String? = null

    @Volatile
    private var diagnosticFailure: Throwable? = null

    private var cancelConnectRequested = false

    @Volatile
    private var startupThread: Thread? = null

    private var closed = false
    private var closeTask: Future<Boolean>? = null

    fun snapshot(): Snapshot = synchronized(lock) {
        val currentOperation = operation
        val ownedEngine = activeEngine
        val currentState = controller.currentState
        val cleanupPending = currentState == DesktopVpnController.State.STOPPED &&
            currentOperation == null &&
            ownedEngine != null
        val visibleState = when {
            cleanupPending -> DesktopVpnController.State.FAILED
            currentState == DesktopVpnController.State.STOPPED && currentOperation == Operation.DISCONNECT ->
                DesktopVpnController.State.STOPPING
            else -> currentState
        }
        Snapshot(
            state = visibleState,
            operationPending = currentOperation != null,
            disconnecting = currentOperation == Operation.DISCONNECT,
            engineId = ownedEngine?.id,
            errorMessage = errorMessage ?: when {
                cleanupPending -> CLEANUP_RETRY
                currentState == DesktopVpnController.State.FAILED ->
                    "VPN-движок или системный туннель завершился с ошибкой. Нажмите «Отключить», чтобы очистить сеанс."
                else -> null
            },
            diagnosticFailure = diagnosticFailure ?: controller.currentFailure,
        )
    }

    fun markVerified(): Boolean = synchronized(lock) {
        !closed && operation == null && activeEngine != null && controller.markVerified()
    }

    /** Callbacks are asynchronous; [engine] ownership transfers only when this returns `true`. */
    fun connect(
        engine: DesktopProxyEngine,
        configJson: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): Boolean = start(engine, configJson, upstreamHosts, bypassLan, ipv6Enabled, null)

    fun connectWithOutcome(
        engine: DesktopProxyEngine,
        configJson: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean = false,
        ipv6Enabled: Boolean = true,
    ): CompletableFuture<StartOutcome> {
        val outcome = CompletableFuture<StartOutcome>()
        start(engine, configJson, upstreamHosts, bypassLan, ipv6Enabled, outcome)
        return outcome
    }

    private fun start(
        engine: DesktopProxyEngine,
        configJson: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean,
        ipv6Enabled: Boolean,
        outcome: CompletableFuture<StartOutcome>?,
    ): Boolean =
        synchronized(lock) {
            if (!canStart()) {
                outcome?.complete(StartOutcome.Rejected)
                return@synchronized false
            }
            activeEngine = engine
            operation = Operation.CONNECT
            errorMessage = null
            diagnosticFailure = null
            cancelConnectRequested = false
            executor.execute {
                val currentThread = Thread.currentThread()
                startupThread = currentThread
                if (cancelConnectRequested) currentThread.interrupt()
                var startOutcome: StartOutcome? = null
                try {
                    val activeTunnelConfig = if (ipv6Enabled) {
                        tunnelConfig
                    } else {
                        tunnelConfig.copy(ipv6Address = null)
                    }
                    val routePlan = DesktopRoutePlanFactory.create(
                        activeTunnelConfig,
                        upstreamHosts,
                        bypassLan,
                        ipv6Enabled,
                    )
                    val state = controller.connect(
                        engine = engine,
                        configJson = configJson,
                        tunnelConfig = activeTunnelConfig,
                        routePlan = routePlan,
                        privilegedProvider = privilegedProvider,
                    )
                    check(
                        state == DesktopVpnController.State.ACTIVE_UNVERIFIED &&
                            controller.currentState == DesktopVpnController.State.ACTIVE_UNVERIFIED
                    ) { "Desktop proxy controller did not reach an active startup state" }
                    startOutcome = StartOutcome.Started
                } catch (failure: Throwable) {
                    diagnosticFailure = failure
                    val stopped = runCatching { controller.stop() }
                        .getOrDefault(DesktopVpnController.State.FAILED) == DesktopVpnController.State.STOPPED
                    val cleanupComplete = stopped && closeEngineIfIdle()
                    if (cleanupComplete) {
                        errorMessage = safeError(failure)
                    } else {
                        errorMessage = "${safeError(failure)} $CLEANUP_RETRY"
                    }
                    startOutcome = StartOutcome.Failed(errorMessage.orEmpty(), cleanupComplete, failure)
                } finally {
                    startupThread = null
                    while (true) {
                        val cancelActiveStart = synchronized(lock) {
                            if (cancelConnectRequested) {
                                when (val completed = startOutcome) {
                                    StartOutcome.Started -> true
                                    is StartOutcome.Failed -> {
                                        if (completed.cleanupComplete) {
                                            errorMessage = null
                                            diagnosticFailure = null
                                            startOutcome = StartOutcome.Cancelled
                                        }
                                        operation = null
                                        cancelConnectRequested = false
                                        false
                                    }
                                    else -> {
                                        operation = null
                                        cancelConnectRequested = false
                                        false
                                    }
                                }
                            } else {
                                operation = null
                                false
                            }
                        }
                        if (!cancelActiveStart) break
                        val stopped = runCatching { controller.stop() }
                            .getOrDefault(DesktopVpnController.State.FAILED) == DesktopVpnController.State.STOPPED
                        val cleanupComplete = stopped && closeEngineIfIdle()
                        if (cleanupComplete) {
                            errorMessage = null
                            diagnosticFailure = null
                            startOutcome = StartOutcome.Cancelled
                        } else {
                            val failure = IllegalStateException("Connect cancellation cleanup is incomplete")
                            diagnosticFailure = failure
                            errorMessage = "$CLEANUP_RETRY"
                            startOutcome = StartOutcome.Failed(errorMessage.orEmpty(), false, failure)
                        }
                    }
                    startOutcome?.let { outcome?.complete(it) }
                }
            }
            true
        }

    private fun canStart(): Boolean =
        !closed &&
            operation == null &&
            controller.currentState == DesktopVpnController.State.STOPPED &&
            activeEngine == null

    fun cancelConnect(): Boolean = synchronized(lock) {
        if (operation != Operation.CONNECT) return@synchronized false
        cancelConnectRequested = true
        startupThread?.interrupt()
        LinuxHelperSessionBroker.cancelPendingStartsAsync(
            setOf("hev", "byedpi", "routes", "warp-full-egress", "fptn-tun", "urnetwork-tun", "singbox-tun", "warp"),
        )
        true
    }

    fun disconnect() {
        synchronized(lock) {
            if (closed) return
            if (operation == Operation.CONNECT) {
                cancelConnectRequested = true
                startupThread?.interrupt()
                return
            }
            if (operation != null || !hasPendingCleanup()) return
            operation = Operation.DISCONNECT
            errorMessage = null
            diagnosticFailure = null
            executor.execute {
                try {
                    val state = controller.stop()
                    if (state == DesktopVpnController.State.STOPPED) {
                        if (!closeEngineIfIdle()) errorMessage = CLEANUP_RETRY
                    } else {
                        errorMessage = "Не удалось очистить системный туннель. $CLEANUP_RETRY"
                    }
                } catch (failure: Throwable) {
                    diagnosticFailure = failure
                    DesktopApplicationExceptionLogging.recordCaught("Proxy", "Clean up system tunnel", failure)
                    errorMessage = "Не удалось отключить системный туннель. $CLEANUP_RETRY"
                } finally {
                    synchronized(lock) { operation = null }
                }
            }
        }
    }

    /** Blocks only while closing the app and keeps the connection retryable after a failure. */
    fun stopAndClose(): Boolean {
        val task = synchronized(lock) {
            closeTask?.let { return@synchronized it }
            if (closed) return true
            closed = true
            if (operation == Operation.CONNECT) {
                cancelConnectRequested = true
                startupThread?.interrupt()
            }
            executor.submit<Boolean> {
                synchronized(lock) {
                    operation = Operation.DISCONNECT
                    errorMessage = null
                    diagnosticFailure = null
                }
                try {
                    if (controller.stop() != DesktopVpnController.State.STOPPED) return@submit false
                    closeEngineIfIdle().also { if (it) executor.shutdown() }
                } catch (failure: Throwable) {
                    diagnosticFailure = failure
                    DesktopApplicationExceptionLogging.recordCaught("Proxy", "Stop proxy controller", failure)
                    false
                } finally {
                    synchronized(lock) { operation = null }
                }
            }.also { closeTask = it }
        }
        var completed = false
        val stopped = try {
            task.get(CLOSE_TIMEOUT_SECONDS, TimeUnit.SECONDS).also { completed = true }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Proxy", "Wait for proxy shutdown", failure)
            false
        }
        if (stopped) {
            executor.shutdown()
        } else if (completed) {
            synchronized(lock) {
                if (closeTask === task) {
                    closeTask = null
                    closed = false
                }
            }
        }
        return stopped
    }

    override fun close() {
        stopAndClose()
    }

    private fun hasPendingCleanup(): Boolean = controller.currentState != DesktopVpnController.State.STOPPED ||
        activeEngine != null

    private fun closeEngineIfIdle(): Boolean {
        if (controller.currentState != DesktopVpnController.State.STOPPED) return false
        val engine = activeEngine ?: return true
        return try {
            if (engine is AutoCloseable) engine.close()
            activeEngine = null
            true
        } catch (failure: Exception) {
            if (diagnosticFailure == null) diagnosticFailure = failure
            DesktopApplicationExceptionLogging.recordCaught("Proxy", "Stop proxy", failure)
            false
        }
    }

    private fun safeError(failure: Throwable): String {
        val fallback = when {
            failure is UnsupportedOperationException -> "Подключение на этой платформе недоступно."
            failure is IllegalArgumentException -> "Параметры VPN-движка недопустимы."
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа."
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа к TUN."
            else -> "Подключение на этой платформе недоступно."
        }
        return DesktopConnectionDiagnostics.sanitizeFailure(failure, fallback)
    }

    companion object {
        private const val CLOSE_TIMEOUT_SECONDS = 20L
        private const val CLEANUP_RETRY = "Нажмите «Отключить», чтобы повторить очистку."

        private fun currentPrivilegedProvider(): HevPrivilegedProvider = when {
            System.getProperty("os.name").startsWith("Linux", ignoreCase = true) ->
                LinuxHevPrivilegedProvider()
            System.getProperty("os.name").startsWith("Windows", ignoreCase = true) ->
                WindowsHevPrivilegedProvider()
            else -> throw UnsupportedOperationException("The desktop tunnel supports Windows and Linux only.")
        }
    }

    private class DesktopVpnControllerAdapter(
        private val controller: DesktopVpnController,
    ) : DesktopProxyRuntimeController {
        override val currentState: DesktopVpnController.State get() = controller.state
        override val currentFailure: Throwable? get() = controller.failure

        override fun markVerified(): Boolean = controller.markVerified()

        override fun connect(
            engine: DesktopProxyEngine,
            configJson: String,
            tunnelConfig: HevSocksTunnelConfig,
            routePlan: RoutePlan,
            privilegedProvider: HevPrivilegedProvider,
        ): DesktopVpnController.State = controller.connect(
            engine,
            configJson,
            tunnelConfig,
            routePlan,
            privilegedProvider,
        )

        override fun stop(): DesktopVpnController.State = controller.stop()
    }
}
