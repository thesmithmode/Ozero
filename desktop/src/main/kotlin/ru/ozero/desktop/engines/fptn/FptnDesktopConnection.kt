package ru.ozero.desktop.engines.fptn

import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopExecutableWorkspace
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.PacketTunnelDevice
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.linuxHelperInstallHint
import ru.ozero.desktop.vpn.routing.PlatformRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.DesktopLanRoutePolicy
import ru.ozero.desktop.vpn.routing.LinuxHelperLease
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsPacketTunnelKind
import java.io.BufferedReader
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.util.Comparator
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class FptnDesktopConnection private constructor(
    private val routeConfigurator: PlatformRouteConfigurator = PlatformRouteConfigurator(),
    private val tunInterfaceExists: () -> Boolean = { Files.exists(FPTN_TUN_SYSFS_PATH) },
    private val resolveServerIpv4: (String) -> String = FptnDesktopServerResolver()::resolveIpv4,
    private val launchRunnerProcessForTesting: ((Path) -> Process)? = null,
    private val runnerStarter: (
        (FptnDesktopToken, FptnDesktopServer, String, Boolean, RoutingMode) -> FptnRunnerSession
    )?,
    private val windowsTunnelFactory: () -> WindowsFptnTunnel = ::startWindowsFptnTunnel,
    private val windowsRelayFactory: (PacketTunnelDevice, Process) -> WindowsFptnRelay = { device, child ->
        WindowsFptnPacketRelay.start(device, child)
    },
) : AutoCloseable {
    constructor(
        routeConfigurator: PlatformRouteConfigurator = PlatformRouteConfigurator(),
        tunInterfaceExists: () -> Boolean = { Files.exists(FPTN_TUN_SYSFS_PATH) },
        resolveServerIpv4: (String) -> String = FptnDesktopServerResolver()::resolveIpv4,
        launchRunnerProcessForTesting: ((Path) -> Process)? = null,
    ) : this(routeConfigurator, tunInterfaceExists, resolveServerIpv4, launchRunnerProcessForTesting, null)

    enum class RoutingMode { FULL_TUNNEL, EGRESS_ONLY }

    data class Snapshot(
        val state: DesktopVpnController.State,
        val operationPending: Boolean,
        val errorMessage: String?,
        val diagnosticFailure: Throwable? = null,
    )

    enum class StartAttemptResult {
        ACTIVE,
        CANCELLED,
        FAILED_CLEANED_UP,
        FAILED_CLEANUP_LEASE_RETAINED,
        NOT_STARTED,
    }

    private enum class Operation { CONNECT, DISCONNECT }

    private val lock = Any()
    private val preflights = FptnPreflightOwner()
    data class VersionedSnapshot(val version: Long, val snapshot: Snapshot)
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-fptn").apply { isDaemon = true }
    }
    private val tunMonitorExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ozero-desktop-fptn-tun-monitor").apply { isDaemon = true }
    }

    @Volatile
    private var tunMonitor: ScheduledFuture<*>? = null

    @Volatile
    private var operation: Operation? = null

    @Volatile private var cancelConnectRequested = false

    @Volatile private var disconnectQueued = false

    @Volatile
    private var state = DesktopVpnController.State.STOPPED

    @Volatile
    private var errorMessage: String? = null

    @Volatile
    private var diagnosticFailure: Throwable? = null

    @Volatile
    private var runner: FptnRunnerSession? = null

    @Volatile
    private var pendingTunLease: AutoCloseable? = null

    @Volatile
    private var pendingWorkspace: Path? = null

    @Volatile
    private var closed = false

    private var closeTask: Future<Boolean>? = null

    private val _observedState = MutableStateFlow(VersionedSnapshot(0, snapshot()))
    val observedState: StateFlow<VersionedSnapshot> = _observedState.asStateFlow()

    private fun publishSnapshot() {
        synchronized(lock) {
            val next = snapshot()
            _observedState.update { previous -> VersionedSnapshot(previous.version + 1, next) }
        }
    }

    fun snapshot(): Snapshot = Snapshot(
        state = state,
        operationPending = operation != null || disconnectQueued,
        errorMessage = errorMessage,
        diagnosticFailure = diagnosticFailure,
    )

    fun connect(token: FptnDesktopToken, server: FptnDesktopServer, sni: String, bypassLan: Boolean = false) {
        scheduleConnect(token, listOf(server), sni, bypassLan, RoutingMode.FULL_TUNNEL, completion = null)
    }

    /** Completes once the startup attempt either reaches ACTIVE or reports its cleanup disposition. */
    fun connectAsync(
        token: FptnDesktopToken,
        server: FptnDesktopServer,
        sni: String,
        bypassLan: Boolean = false,
    ): CompletableFuture<StartAttemptResult> {
        val completion = FptnStartAttemptCompletion()
        scheduleConnect(token, listOf(server), sni, bypassLan, RoutingMode.FULL_TUNNEL, completion)
        return completion.future
    }

    fun connectEgressAsync(
        token: FptnDesktopToken,
        server: FptnDesktopServer,
        sni: String,
        policyGroupId: String? = null,
    ): CompletableFuture<StartAttemptResult> {
        return connectEgressAsync(token, listOf(server), sni, policyGroupId, automatic = false)
    }

    /** Preflight candidates before acquiring a tunnel for the selected process. */
    internal fun connectEgressAsync(
        token: FptnDesktopToken,
        candidates: List<FptnDesktopServer>,
        sni: String,
        policyGroupId: String? = null,
        censorshipStrategy: String = "SNI",
        automatic: Boolean,
    ): CompletableFuture<StartAttemptResult> {
        val completion = FptnStartAttemptCompletion()
        scheduleConnect(
            token,
            candidates.toList(),
            sni,
            bypassLan = false,
            routingMode = RoutingMode.EGRESS_ONLY,
            completion = completion,
            policyGroupId = policyGroupId,
            censorshipStrategy = censorshipStrategy,
            automatic = automatic,
        )
        return completion.future
    }

    fun activeEgressTarget(): DesktopFptnEgressTarget? = synchronized(lock) {
        if (!state.isActive() || operation != null) return@synchronized null
        runner?.egressTarget?.takeIf(DesktopFptnEgressTarget::isReady)
    }

    fun markVerified(): Boolean = synchronized(lock) {
        if (state != DesktopVpnController.State.ACTIVE_UNVERIFIED || operation != null) return@synchronized false
        val active = runner ?: return@synchronized false
        if (!active.process.isAlive || active.egressTarget?.isReady() == false) return@synchronized false
        state = DesktopVpnController.State.VERIFIED
        publishSnapshot()
        true
    }

    private fun isIdle() = state == DesktopVpnController.State.STOPPED && !hasPendingCleanup()

    private fun isBusy() = disconnectQueued || operation != null

    private fun scheduleConnect(
        token: FptnDesktopToken,
        candidates: List<FptnDesktopServer>,
        sni: String,
        bypassLan: Boolean,
        routingMode: RoutingMode,
        completion: FptnStartAttemptCompletion?,
        policyGroupId: String? = null,
        censorshipStrategy: String = "SNI",
        automatic: Boolean = false,
    ) {
        if (candidates.isEmpty() || !isValidDesktopFptnSniDomain(sni)) {
            require(completion != null) { "Invalid FPTN SNI domain" }
            completion.failed(cleanupLeaseRetained = false)
            return
        }
        val accepted = synchronized(lock) {
            if (
                closed ||
                isBusy() ||
                !isIdle()
            ) {
                false
            } else {
                operation = Operation.CONNECT
                cancelConnectRequested = false
                preflights.reset()
                state = DesktopVpnController.State.STARTING
                errorMessage = null
                diagnosticFailure = null
                publishSnapshot()
                executor.execute {
                    var attemptResult = StartAttemptResult.FAILED_CLEANED_UP
                    try {
                        val active = startCandidates(token, candidates, sni, bypassLan, routingMode, policyGroupId, censorshipStrategy, automatic)
                        val cancelled = publishStartedRunner(active)
                        if (cancelled) {
                            try {
                                stopRunner()
                                attemptResult = StartAttemptResult.CANCELLED
                            } catch (cleanupFailure: Throwable) {
                                diagnosticFailure = cleanupFailure
                                errorMessage = CLEANUP_FAILED
                                state = DesktopVpnController.State.FAILED
                                attemptResult = StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED
                            }
                        } else {
                            watchFptnUnexpectedExit(active, ::scheduleUnexpectedExitCleanup)
                            watchLinuxTun(active)
                            attemptResult = StartAttemptResult.ACTIVE
                        }
                    } catch (failure: Throwable) {
                        val cleanupLeaseRetained = hasPendingCleanup()
                        if (cancelConnectRequested && !cleanupLeaseRetained) {
                            errorMessage = null
                            diagnosticFailure = null
                            state = DesktopVpnController.State.STOPPED
                            attemptResult = StartAttemptResult.CANCELLED
                        } else {
                            diagnosticFailure = failure
                            errorMessage = safeFailure(failure)
                            state = DesktopVpnController.State.FAILED
                            attemptResult = classifyFptnStartupFailure(cleanupLeaseRetained)
                        }
                    } finally {
                        synchronized(lock) {
                            operation = null
                            cancelConnectRequested = false
                            publishSnapshot()
                        }
                    }
                    if (attemptResult == StartAttemptResult.ACTIVE) {
                        completion?.active()
                    } else if (attemptResult == StartAttemptResult.CANCELLED) {
                        completion?.cancelled()
                    } else {
                        completion?.failed(
                            cleanupLeaseRetained = attemptResult == StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED,
                        )
                    }
                }
                true
            }
        }
        if (!accepted) completion?.notStarted()
    }

    private fun startCandidates(
        token: FptnDesktopToken,
        candidates: List<FptnDesktopServer>,
        sni: String,
        bypassLan: Boolean,
        routingMode: RoutingMode,
        policyGroupId: String?,
        censorshipStrategy: String,
        automatic: Boolean,
    ): FptnRunnerSession {
        if (runnerStarter != null) {
            return startFptnCandidates(candidates, automatic, ::checkConnectCancellation, ::hasPendingCleanup) { server, _ ->
                runnerStarter.invoke(token, server, sni, bypassLan, routingMode)
            }
        }
        try {
            val selected = selectFptnPreflight(candidates, automatic, { cancelConnectRequested },
                authenticate = { server, timeoutMs, gate ->
                    authenticatePreflight(token, server, sni, censorshipStrategy, timeoutMs, gate)
                },
                finishBatch = { winner, _ -> preflights.retireExcept(winner?.process) },
            )
            checkConnectCancellation()
            preflights.transfer(selected.process)
            return activateRunner(selected, bypassLan, routingMode, policyGroupId, automatic)
        } catch (failure: Throwable) {
            try {
                preflights.retireAll()
            } catch (cleanupFailure: Throwable) {
                failure.addSuppressed(cleanupFailure)
                throw IllegalStateException(CLEANUP_FAILED, failure)
            }
            throw failure
        }
    }

    private data class AuthenticatedPreflight(val process: Process, val output: BufferedReader, val workspace: Path)

    private fun authenticatePreflight(
        token: FptnDesktopToken,
        server: FptnDesktopServer,
        sni: String,
        censorshipStrategy: String,
        timeoutMs: Long,
        gate: FptnPreflightGate,
    ): AuthenticatedPreflight {
        val serverIpv4 = resolveFptnCandidateIpv4(server.host, true, resolveServerIpv4)
        checkConnectCancellation()
        val (workspace, child) = gate.enter {
            val workspace = DesktopExecutableWorkspace.create("ozero-fptn-", linux = !isWindows())
            val child = preflights.launch(workspace) {
                launchRunnerProcessForTesting?.invoke(workspace)
                    ?: launchFptnRunnerProcess(workspace, javaClass, isWindows())
            }
            workspace to child
        }
        ru.ozero.desktop.settings.DesktopEngineOutputLogger("FPTN").drain(child.errorStream)
        writeFptnStartupRequest(child, token, server, serverIpv4, sni, censorshipStrategy, timeoutMs)
        val output = child.inputStream.bufferedReader(StandardCharsets.UTF_8)
        val event = readFptnEvent(output, child, true, { cancelConnectRequested || gate.closed }, "AUTHENTICATED", timeoutMs)
        requireFptnEvent(event, "AUTHENTICATED", ::errorForCode)
        checkConnectCancellation()
        return AuthenticatedPreflight(child, output, workspace)
    }

    private fun publishStartedRunner(active: FptnRunnerSession): Boolean = synchronized(lock) {
        runner = active
        if (cancelConnectRequested) {
            true
        } else {
            state = DesktopVpnController.State.ACTIVE_UNVERIFIED
            false
        }
    }

    fun cancelConnect(): Boolean = synchronized(lock) {
        if (operation != Operation.CONNECT || state != DesktopVpnController.State.STARTING) return@synchronized false
        cancelConnectRequested = true
        preflights.cancel()
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("fptn-tun", "routes"))
        true
    }

    fun disconnect() {
        synchronized(lock) {
            if (closed || disconnectQueued || operation == Operation.DISCONNECT) return
            if (operation == null && !hasPendingCleanup() && state == DesktopVpnController.State.STOPPED) return
            disconnectQueued = true
            if (operation == Operation.CONNECT) {
                cancelConnectRequested = true
                preflights.cancel()
                LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("fptn-tun", "routes"))
            } else {
                operation = Operation.DISCONNECT
                state = DesktopVpnController.State.STOPPING
                errorMessage = null
            }
            publishSnapshot()
            executor.execute {
                synchronized(lock) {
                    operation = Operation.DISCONNECT
                    state = DesktopVpnController.State.STOPPING
                    publishSnapshot()
                }
                try {
                    stopRunner()
                } catch (failure: Throwable) {
                    state = DesktopVpnController.State.FAILED
                    errorMessage = CLEANUP_FAILED
                    diagnosticFailure = failure
                } finally {
                    synchronized(lock) {
                        operation = null
                        disconnectQueued = false
                        publishSnapshot()
                    }
                }
            }
        }
    }

    /** Waits for the queued disconnect, including route and TUN cleanup. */
    fun disconnectAndWait(): Boolean {
        disconnect()
        val task = try {
            synchronized(lock) {
                if (closed) {
                    return state == DesktopVpnController.State.STOPPED && operation == null && !hasPendingCleanup()
                }
                executor.submit<Boolean> {
                    state == DesktopVpnController.State.STOPPED && operation == null && !hasPendingCleanup()
                }
            }
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Queue FPTN cleanup", failure)
            return false
        }
        return try {
            task.get(STOP_TIMEOUT_SECONDS + 5L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Wait for FPTN cleanup", failure)
            false
        }
    }

    fun stopAndClose(): Boolean {
        val task = synchronized(lock) {
            closeTask?.let { return@synchronized it }
            if (closed) return true
            closed = true
            if (operation == Operation.CONNECT) {
                cancelConnectRequested = true
                preflights.cancel()
                LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("fptn-tun", "routes"))
                state = DesktopVpnController.State.STOPPING
                publishSnapshot()
            }
            executor.submit<Boolean> {
                synchronized(lock) {
                    operation = Operation.DISCONNECT
                    publishSnapshot()
                }
                try {
                    stopRunner()
                    true
                } catch (failure: Throwable) {
                    DesktopApplicationExceptionLogging.recordCaught("FPTN", "Stop FPTN process", failure)
                    state = DesktopVpnController.State.FAILED
                    errorMessage = CLEANUP_FAILED
                    diagnosticFailure = failure
                    false
                } finally {
                    synchronized(lock) {
                        operation = null
                        publishSnapshot()
                    }
                }
            }.also { closeTask = it }
        }
        var completed = false
        val stopped = try {
            task.get(STOP_TIMEOUT_SECONDS + 5L, TimeUnit.SECONDS).also { completed = true }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("FPTN", "Stop FPTN connection", failure)
            false
        }
        if (stopped) {
            executor.shutdown()
            tunMonitorExecutor.shutdownNow()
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
        check(stopAndClose()) { CLEANUP_FAILED }
    }

    private fun activateRunner(
        selected: AuthenticatedPreflight,
        bypassLan: Boolean,
        routingMode: RoutingMode,
        policyGroupId: String?,
        automatic: Boolean,
    ): FptnRunnerSession {
        val child = selected.process
        val output = selected.output
        val workspace = selected.workspace
        var routeLease: AutoCloseable? = null
        var tunLease: AutoCloseable? = null
        var windowsSession: WindowsFptnTunnel? = null
        var windowsCleanup: WindowsFptnPacketCleanup? = null
        try {
            checkConnectCancellation()
            if (isWindows()) {
                val session = try {
                    windowsTunnelFactory()
                } catch (failure: RouteConfigurationException) {
                    tunLease = failure.pendingCleanup
                    pendingTunLease = tunLease
                    throw failure
                }
                windowsSession = session
                windowsCleanup = WindowsFptnPacketCleanup(session.lease)
                tunLease = windowsCleanup
                pendingTunLease = tunLease
            } else {
                tunLease = try {
                    LinuxRouteConfigurator().createFptnTunLease(policyGroupId)
                } catch (failure: RouteConfigurationException) {
                    tunLease = failure.pendingCleanup
                    pendingTunLease = tunLease
                    throw failure
                }
                pendingTunLease = tunLease
            }
            checkConnectCancellation()
            val relay = windowsSession?.let { windowsRelayFactory(it.device, child) }
            windowsCleanup?.relay = relay
            synchronized(lock) {
                checkConnectCancellation()
                writeFptnContinuation(child, relay)
            }
            val ready = if (automatic) readEvent(output, child, true) else readEvent(output, child)
            requireFptnEvent(ready, "READY", ::errorForCode)
            val negotiatedPlan = parseRoutePlan(ready, bypassLan = bypassLan)
            checkConnectCancellation()
            routeLease = if (routingMode == RoutingMode.EGRESS_ONLY) {
                NO_ROUTE_LEASE
            } else {
                try {
                    routeConfigurator.activate(negotiatedPlan)
                } catch (failure: RouteConfigurationException) {
                    routeLease = failure.pendingCleanup
                    throw failure
                }
            }
            val egressTarget = if (routingMode == RoutingMode.EGRESS_ONLY) {
                DesktopFptnEgressTarget.create(
                    negotiatedPlan,
                    processAlive = child::isAlive,
                    exit = child.onExit().thenApply { it.exitValue() },
                    interfaceExists = { isWindows() || tunInterfaceExists() },
                    parentHelperLeaseId = (tunLease as? LinuxHelperLease)?.leaseId,
                    isWindows = isWindows(),
                )
            } else {
                null
            }
            val active = FptnRunnerSession(
                child,
                output,
                child.outputStream,
                routeLease,
                tunLease ?: NO_ROUTE_LEASE,
                workspace,
                egressTarget,
                relay?.failure,
            )
            check(child.isAlive) { "FPTN host runner exited during route activation" }
            check(relay?.failure?.isDone != true) { "FPTN packet channel failed during startup" }
            routeLease = null
            pendingTunLease = null
            tunLease = null
            return active
        } catch (failure: Throwable) {
            rollbackFailedStart(failure, child, routeLease, tunLease, workspace)
        }
    }

    /**
     * Releases everything a failed [activateRunner] acquired. When cleanup itself fails, the still-owned
     * process and leases stay published as [runner] so a later stop can retry their release.
     * Before process creation, the pending TUN lease and workspace are tracked separately.
     */
    private fun rollbackFailedStart(
        failure: Throwable,
        process: Process?,
        routeLease: AutoCloseable?,
        tunLease: AutoCloseable?,
        workspace: Path,
    ): Nothing {
        val remaining = retireFailedFptnStart(process, routeLease, tunLease, workspace) {
            pendingTunLease = null
        } ?: throw failure
        if (process == null) {
            pendingWorkspace = workspace
        } else {
            runner = FptnRunnerSession(
                process,
                process.inputStream.bufferedReader(StandardCharsets.UTF_8),
                process.outputStream,
                remaining.routeLease ?: NO_ROUTE_LEASE,
                remaining.tunLease ?: NO_ROUTE_LEASE,
                workspace,
                null,
            )
            pendingTunLease = null
        }
        failure.addSuppressed(remaining.failure)
        throw IllegalStateException(CLEANUP_FAILED, failure)
    }

    private fun hasPendingCleanup() =
        runner != null || pendingTunLease != null || pendingWorkspace != null || preflights.hasPending()

    private fun checkConnectCancellation() {
        if (cancelConnectRequested) throw CancellationException("FPTN startup cancelled")
    }

    private fun stopRunner() {
        tunMonitor?.cancel(false)
        tunMonitor = null
        preflights.retireAll()
        val active = runner
        if (active == null) {
            pendingTunLease?.close()
            pendingTunLease = null
            pendingWorkspace?.let(::deleteTree)
            pendingWorkspace = null
        } else {
            stopFptnHostProcess(active.process, active.controlInput)
            active.releaseRouteLease()
            active.releaseTunLease()
            deleteTree(active.workspace)
            runner = null
        }
        state = DesktopVpnController.State.STOPPED
        errorMessage = null
        diagnosticFailure = null
        publishSnapshot()
    }

    private fun watchLinuxTun(active: FptnRunnerSession) {
        if (isWindows()) return
        tunMonitor?.cancel(false)
        tunMonitor = tunMonitorExecutor.scheduleWithFixedDelay(
            {
                if (isFptnTunLost(
                        isLinux = true,
                        currentSession = runner === active,
                        sessionActive = state.isActive(),
                        interfaceExists = runCatching(tunInterfaceExists).getOrDefault(true),
                    )
                ) {
                    scheduleUnexpectedExitCleanup(
                        active,
                        if (active.egressTarget == null) FPTN_TUN_LOST else FPTN_EGRESS_TUN_LOST,
                    )
                }
            },
            TUN_MONITOR_INITIAL_DELAY_MS,
            TUN_MONITOR_INTERVAL_MS,
            TimeUnit.MILLISECONDS,
        )
    }

    private fun scheduleUnexpectedExitCleanup(active: FptnRunnerSession, reason: String) {
        runCatching {
            executor.execute {
                var retainedEgress = false
                val shouldClean = synchronized(lock) {
                    val currentOperation = operation
                    if (runner !== active ||
                        !state.isActive() ||
                        currentOperation != null
                    ) {
                        false
                    } else if (active.egressTarget != null) {
                        // The policy owns the route/device dependency. An independent
                        // FPTN cleanup would compete with policy Stop or tear down
                        // its parent before protection has been released.
                        retainedEgress = true
                        tunMonitor?.cancel(false)
                        tunMonitor = null
                        state = DesktopVpnController.State.FAILED
                        errorMessage = reason
                        diagnosticFailure = IllegalStateException(reason)
                        publishSnapshot()
                        false
                    } else {
                        operation = Operation.DISCONNECT
                        state = DesktopVpnController.State.STOPPING
                        publishSnapshot()
                        true
                    }
                }
                // On interface loss the child may still be alive. Notify the policy
                // owner without the FPTN lock before any explicit cleanup request.
                if (retainedEgress) {
                    active.egressTarget?.exit?.completeExceptionally(IllegalStateException(reason))
                }
                if (!shouldClean) return@execute

                val cleanup = cleanupFptnRunnerAfterUnexpectedExit(reason) { stopRunner() }
                if (cleanup.cleanupComplete) {
                    state = DesktopVpnController.State.STOPPED
                    errorMessage = cleanup.reason
                } else {
                    state = DesktopVpnController.State.FAILED
                    errorMessage = CLEANUP_FAILED
                }
                operation = null
                publishSnapshot()
            }
        }
    }

    internal fun parseRoutePlan(
        event: JSONObject,
        windows: Boolean = isWindows(),
        bypassLan: Boolean = false,
    ): RoutePlan = parseFptnRoutePlan(event, windows, bypassLan)

    internal fun readEvent(reader: BufferedReader, process: Process): JSONObject = readEvent(reader, process, false)

    private fun readEvent(reader: BufferedReader, process: Process, automatic: Boolean): JSONObject =
        readFptnEvent(reader, process, automatic, { cancelConnectRequested })

    internal fun safeFailure(failure: Throwable): String = safeFptnFailure(failure)

    internal fun errorForCode(code: Int): String = fptnErrorForCode(code)

    private fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

    companion object {
        internal fun forTesting(
            routeConfigurator: PlatformRouteConfigurator = PlatformRouteConfigurator(),
            tunInterfaceExists: () -> Boolean = { Files.exists(FPTN_TUN_SYSFS_PATH) },
            resolveServerIpv4: (String) -> String = FptnDesktopServerResolver()::resolveIpv4,
            launchRunnerProcessForTesting: ((Path) -> Process)? = null,
            runnerStarter: (FptnDesktopToken, FptnDesktopServer, String, Boolean, RoutingMode) -> FptnRunnerSession,
        ) = FptnDesktopConnection(
            routeConfigurator, tunInterfaceExists, resolveServerIpv4, launchRunnerProcessForTesting, runnerStarter,
        )

        internal fun forWindowsPacketTesting(
            tunInterfaceExists: () -> Boolean,
            resolveServerIpv4: (String) -> String,
            launch: (Path) -> Process,
            tunnelFactory: () -> WindowsFptnTunnel,
            relayFactory: (PacketTunnelDevice, Process) -> WindowsFptnRelay,
        ) = FptnDesktopConnection(
            PlatformRouteConfigurator(), tunInterfaceExists, resolveServerIpv4, launch, null,
            tunnelFactory, relayFactory,
        )

        private val FPTN_TUN_SYSFS_PATH = Path.of("/sys/class/net/ozero-fptn")
        private val NO_ROUTE_LEASE = AutoCloseable {}
    }
}

private fun launchFptnRunnerProcess(workspace: Path, resourceClass: Class<*>, windows: Boolean): Process {
    val installed = if (windows) null else installedLinuxFptnRunner(resourceClass)
    val runnerPath = installed ?: stageFptnRuntime(workspace, resourceClass)
    val command = ru.ozero.desktop.settings.parentBoundCommand(
        listOf(runnerPath.toString()),
        noNewPrivileges = installed != null,
    )
    val builder = ProcessBuilder(command)
        .directory(workspace.toFile())
        .redirectErrorStream(false)
    if (installed == null) {
        prependFptnRuntimePath(builder.environment(), workspace, windows)
    } else {
        val environment = builder.environment()
        environment.keys.filter { it.startsWith("LD_") }.forEach(environment::remove)
        environment["LD_LIBRARY_PATH"] = installed.parent.toString()
    }
    return ru.ozero.desktop.settings.startParentBoundProcess(builder)
}

private fun watchFptnUnexpectedExit(active: FptnRunnerSession, schedule: (FptnRunnerSession, String) -> Unit) {
    active.packetFailure?.whenComplete { _, _ ->
        schedule(active, "FPTN packet channel disconnected")
    }
    active.process.onExit().whenComplete { exitedProcess, exitFailure ->
        val exitCode = if (exitFailure == null) runCatching { exitedProcess.exitValue() }.getOrNull() else null
        schedule(
            active,
            exitCode?.let { "$CONNECTION_EXITED (code $it)" }
                ?: "$CONNECTION_EXITED (exit status unavailable)"
        )
    }
}

private fun writeFptnStartupRequest(
    child: Process,
    token: FptnDesktopToken,
    server: FptnDesktopServer,
    serverIpv4: String,
    sni: String,
    censorshipStrategy: String,
    timeoutMs: Long,
) {
    val request = JSONObject()
        .put("version", 1)
        .put("preflight", true)
        .put("loginTimeoutMs", timeoutMs)
        .put("serverHost", serverIpv4)
        .put("serverPort", server.port)
        .put("sni", sni)
        .put("censorshipStrategy", censorshipStrategy)
        .put("md5Fingerprint", server.md5Fingerprint)
        .put("username", token.username)
        .put("password", token.password)
        .put("interfaceName", "ozero-fptn")
        .put("mtu", DEFAULT_MTU)
    child.outputStream.write((request.toString() + "\n").toByteArray(StandardCharsets.UTF_8))
    child.outputStream.flush()
}

private fun writeFptnContinuation(child: Process, relay: WindowsFptnRelay?) {
    val command = if (relay == null) {
        "CONTINUE\n"
    } else {
        JSONObject().put("command", "CONTINUE").put("packetPort", relay.port)
            .put("packetSecret", relay.secretHex()).toString() + "\n"
    }
    child.outputStream.write(command.toByteArray(StandardCharsets.UTF_8))
    child.outputStream.flush()
}

private fun resolveFptnCandidateIpv4(
    host: String,
    automatic: Boolean,
    resolveServerIpv4: (String) -> String,
): String = try {
    resolveServerIpv4(host)
} catch (failure: RouteConfigurationException) {
    if (!automatic || failure.pendingCleanup != null) throw failure
    throw FptnRetryableEndpointFailure("FPTN server could not be reached", failure)
}

private fun requireFptnEvent(event: JSONObject, expected: String, errorForCode: (Int) -> String) {
    if (event.optString("event") == expected) return
    val code = event.optInt("code", ERROR_INTERNAL)
    val message = errorForCode(code)
    if (code == ERROR_CREDENTIAL_REJECTED) throw FptnCredentialRejected()
    throw if (code == ERROR_AUTH || code == ERROR_RESOLVE) {
        FptnRetryableEndpointFailure(message)
    } else {
        IllegalStateException(message)
    }
}

private data class FailedFptnRetirement(
    val failure: Throwable,
    val routeLease: AutoCloseable?,
    val tunLease: AutoCloseable?,
)

/** Retire the exact child before routes and TUN; report only still-owned resources on failure. */
private fun retireFailedFptnStart(
    process: Process?,
    routeLease: AutoCloseable?,
    tunLease: AutoCloseable?,
    workspace: Path,
    tunReleased: () -> Unit,
): FailedFptnRetirement? {
    var cleanupFailure: Throwable? = null
    var remainingRouteLease = routeLease
    var remainingTunLease = tunLease
    try {
        process?.let { stopFptnHostProcess(it) }
    } catch (error: Throwable) {
        cleanupFailure = error
    }
    if (cleanupFailure == null) {
        try {
            remainingRouteLease?.close()
            remainingRouteLease = null
            remainingTunLease?.close()
            remainingTunLease = null
            tunReleased()
            deleteTree(workspace)
        } catch (error: Throwable) {
            cleanupFailure = error
        }
    }
    return cleanupFailure?.let { FailedFptnRetirement(it, remainingRouteLease, remainingTunLease) }
}

/** Sequential fallback owns each candidate until its cleanup is complete. */
private fun startFptnCandidates(
    candidates: List<FptnDesktopServer>,
    automatic: Boolean,
    checkConnectCancellation: () -> Unit,
    hasPendingCleanup: () -> Boolean,
    start: (FptnDesktopServer, Boolean) -> FptnRunnerSession,
): FptnRunnerSession {
    var lastFailure: FptnRetryableEndpointFailure? = null
    var retryDeadlineNs: Long? = null
    for (server in candidates) {
        checkConnectCancellation()
        if (retryDeadlineNs?.let { System.nanoTime() - it >= 0 } == true) break
        try {
            return start(server, automatic)
        } catch (failure: FptnRetryableEndpointFailure) {
            // A helper/route/ownership failure never retries. Even endpoint failures
            // can continue only when rollback retired every acquired resource.
            if (!automatic || hasPendingCleanup()) throw failure
            lastFailure = failure
            // Do not charge the user's initial Polkit prompt against fallback.
            if (retryDeadlineNs == null) {
                retryDeadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(AUTO_RETRY_BUDGET_SECONDS)
            }
        }
    }
    checkConnectCancellation()
    throw checkNotNull(lastFailure)
}

private fun DesktopVpnController.State.isActive(): Boolean =
    this == DesktopVpnController.State.ACTIVE_UNVERIFIED || this == DesktopVpnController.State.VERIFIED

internal fun isValidDesktopFptnSniDomain(domain: String): Boolean =
    domain.length <= MAX_SNI_LENGTH && SNI_PATTERN.matches(domain)

private val SNI_PATTERN = Regex(
    "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?" +
        "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*",
)

private const val CONNECTION_EXITED =
    "Сеанс FPTN завершился неожиданно. Нажмите «Отключить», чтобы очистить маршруты."
private const val FPTN_EGRESS_TUN_LOST =
    "Исчез интерфейс TUN FPTN. Защищённые маршруты сохраняются до отключения."
private const val FPTN_TUN_LOST = "Исчез интерфейс TUN FPTN. Маршруты и защищённая аренда маршрутов очищены."
private const val MAX_SNI_LENGTH = 253
private const val DEFAULT_MTU = 1420
private const val ERROR_INTERNAL = 9
private const val TUN_MONITOR_INITIAL_DELAY_MS = 500L
private const val TUN_MONITOR_INTERVAL_MS = 500L
private const val START_TIMEOUT_SECONDS = 180L

// Native desktop auth and TUN ownership are one serialized operation. Bound retries
// by monotonic time rather than permanently excluding later servers in long tokens.
private const val AUTO_RETRY_BUDGET_SECONDS = 45L
private const val AUTO_CANDIDATE_TIMEOUT_SECONDS = 15L

internal class FptnRetryableEndpointFailure(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
private const val MAX_EVENT_LENGTH = 64 * 1024

private fun readFptnEvent(
    reader: BufferedReader,
    process: Process,
    automatic: Boolean,
    isCancelled: () -> Boolean,
    expected: String = "READY",
    timeoutMs: Long? = null,
): JSONObject {
    if (!process.isAlive) {
        // The native runner flushes ERROR before exiting. Read only buffered data: a stale READY
        // must never activate routes, and a pipe left open by another process must not delay cleanup.
        val terminal = runCatching {
            readBoundedFptnEvent(reader, MAX_EVENT_LENGTH, availableOnly = true)?.let { JSONObject(it) }
        }.getOrNull()
        if (terminal?.optString("event") == "ERROR") return terminal
        if (expected == "AUTHENTICATED") throw FptnRetryableEndpointFailure("FPTN host runner exited before authentication")
        fptnReadinessFailure("FPTN host runner exited before readiness")
    }
    val line = try {
        val timeoutSeconds = if (automatic) AUTO_CANDIDATE_TIMEOUT_SECONDS else START_TIMEOUT_SECONDS
        awaitFptnEvent(timeoutMs ?: TimeUnit.SECONDS.toMillis(timeoutSeconds), TimeUnit.MILLISECONDS, isCancelled) {
            readBoundedFptnEvent(reader, MAX_EVENT_LENGTH)
        }
    } catch (cancelled: CancellationException) {
        process.destroyForcibly()
        if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            fptnReadinessFailure(CLEANUP_FAILED, cancelled)
        }
        throw cancelled
    } catch (timeout: java.util.concurrent.TimeoutException) {
        process.destroyForcibly()
        if (!process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            fptnReadinessFailure(CLEANUP_FAILED, timeout)
        }
        if (automatic) throw FptnRetryableEndpointFailure("FPTN host runner readiness timed out", timeout)
        fptnReadinessFailure("FPTN host runner readiness timed out", timeout)
    } ?: if (expected == "AUTHENTICATED") {
        throw FptnRetryableEndpointFailure("FPTN host runner closed its authentication stream")
    } else {
        fptnReadinessFailure("FPTN host runner closed its event stream")
    }
    val event = runCatching { JSONObject(line) }.getOrElse {
        fptnReadinessFailure("FPTN host runner returned an invalid event (${line.length} characters)")
    }
    if (event.optString("event") != expected && event.optString("event") != "ERROR") {
        fptnReadinessFailure("FPTN host runner returned an unexpected event")
    }
    return event
}

private fun fptnReadinessFailure(message: String, cause: Throwable? = null): Nothing =
    throw if (cause == null) IllegalStateException(message) else IllegalStateException(message, cause)

private fun parseFptnRoutePlan(event: JSONObject, windows: Boolean, bypassLan: Boolean): RoutePlan {
    val dnsServers = event.getJSONArray("dnsServers").stringValues().also { values ->
        require(values.size == 2) { "FPTN host runner returned an incomplete DNS configuration" }
    }
    return RoutePlan(
        interfaceName = event.getString("interfaceName"),
        addresses = event.getJSONArray("addresses").stringValues(),
        mtu = event.getInt("mtu"),
        fwmark = if (windows) null else RoutePlan.MARKED_PROXY_FWMARK,
        tunnelRoutes = if (bypassLan) {
            DesktopLanRoutePolicy.tunnelRoutes(
                event.getJSONArray("tunnelRoutes").stringValues().any {
                    RouteInputs.network(it).address.family == 6
                },
            )
        } else {
            event.getJSONArray("tunnelRoutes").stringValues()
        },
        bypassRoutes = event.getJSONArray("bypassRoutes").stringValues(),
        bypassLan = bypassLan,
        externalTunnel = !windows,
        dnsServers = dnsServers,
    )
}

private fun JSONArray.stringValues(): List<String> = (0 until length())
    .mapNotNull { index -> optString(index).takeIf(String::isNotBlank) }

private fun safeFptnFailure(failure: Throwable): String = linuxHelperInstallHint(failure) ?: when (failure.message) {
    "FPTN authentication failed", "FPTN credentials rejected" -> "Проверьте токен и выбранный сервер FPTN."
    "FPTN server could not be reached" -> "Не удалось подключиться к серверу FPTN."
    "FPTN tunnel could not start" -> "Не удалось запустить FPTN туннель."
    CLEANUP_FAILED -> CLEANUP_FAILED
    else -> "Не удалось подключить FPTN. Проверьте настройки и повторите попытку."
}

private fun fptnErrorForCode(code: Int): String = when (code) {
    ERROR_AUTH -> "FPTN authentication failed"
    ERROR_RESOLVE -> "FPTN server could not be reached"
    ERROR_TUN -> "FPTN tunnel could not start"
    else -> "FPTN connection failed"
}

private fun stageFptnRuntime(workspace: Path, resourceClass: Class<*>): Path {
    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val arch = System.getProperty("os.arch").lowercase()
    require(arch in setOf("amd64", "x86_64", "x64")) { "FPTN desktop runtime supports x64 only" }
    val platform = if (windows) {
        "windows-x86_64"
    } else {
        require(System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
            "FPTN desktop runtime supports Windows and Linux only"
        }
        "linux-x86_64"
    }
    val runnerName = if (windows) "fptn-desktop-host.exe" else "fptn-desktop-host"
    val libraryName = if (windows) "fptn_desktop_host.dll" else "libfptn_desktop_host.so"
    val resources = listOf(runnerName, libraryName)
    resources.forEach { name ->
        val resource = "/native/fptn/$platform/$name"
        val bytes = resourceClass.getResourceAsStream(resource)?.use { it.readBytes() }
            ?: throw IllegalStateException("FPTN desktop runtime resource is missing")
        val target = workspace.resolve(name)
        Files.write(target, bytes)
        if (!windows && name == runnerName) {
            Files.setPosixFilePermissions(
                target,
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
            )
        }
    }
    return workspace.resolve(runnerName)
}

private fun deleteTree(root: Path) {
    if (!Files.exists(root)) return
    Files.walk(root).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
    }
}

private const val ERROR_RESOLVE = 2
private const val ERROR_AUTH = 3
private const val ERROR_CREDENTIAL_REJECTED = 10
private const val ERROR_TUN = 5
private const val CLEANUP_FAILED =
    "Не удалось полностью остановить FPTN или очистить маршруты. Повторите отключение."
private const val STOP_TIMEOUT_SECONDS = 10L

private fun stopFptnHostProcess(process: Process, controlInput: java.io.OutputStream = process.outputStream) {
    if (!process.isAlive) return
    val controlFailure = try {
        controlInput.write(0)
        controlInput.flush()
        controlInput.close()
        null
    } catch (failure: IOException) {
        // A previous stop can already have closed stdin while the runner is still exiting.
        if (!process.isAlive) return
        failure
    }
    val stopped = try {
        process.waitFor(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (failure: IllegalStateException) {
        if (process.isAlive) throw failure
        true
    }
    if (!stopped && process.isAlive) {
        throw IllegalStateException("FPTN host runner did not stop cleanly", controlFailure)
    }
}

internal data class FptnRunnerSession(
    val process: Process,
    val eventReader: BufferedReader,
    val controlInput: java.io.OutputStream,
    val routeLease: AutoCloseable,
    val tunLease: AutoCloseable,
    val workspace: Path,
    val egressTarget: DesktopFptnEgressTarget?,
    val packetFailure: CompletableFuture<Throwable>? = null,
) {
    private var routeReleased = false
    private var tunReleased = false

    fun releaseRouteLease() {
        if (!routeReleased) {
            routeLease.close()
            routeReleased = true
        }
    }

    fun releaseTunLease() {
        if (!tunReleased) {
            tunLease.close()
            tunReleased = true
        }
    }
}

internal data class WindowsFptnTunnel(val device: PacketTunnelDevice, val lease: AutoCloseable)

private fun startWindowsFptnTunnel(): WindowsFptnTunnel {
    val session = WindowsNetworkBrokerClient.shared.startPacketSession(WindowsPacketTunnelKind.FPTN)
    return WindowsFptnTunnel(session.device, session.lease)
}

private class WindowsFptnPacketCleanup(private val lease: AutoCloseable) : AutoCloseable {
    var relay: WindowsFptnRelay? = null
    private var leaseClosed = false

    @Synchronized
    override fun close() {
        relay?.close()
        relay = null
        if (!leaseClosed) {
            lease.close()
            leaseClosed = true
        }
    }
}

internal fun classifyFptnStartupFailure(
    cleanupLeaseRetained: Boolean,
): FptnDesktopConnection.StartAttemptResult = if (cleanupLeaseRetained) {
    FptnDesktopConnection.StartAttemptResult.FAILED_CLEANUP_LEASE_RETAINED
} else {
    FptnDesktopConnection.StartAttemptResult.FAILED_CLEANED_UP
}

internal data class FptnUnexpectedExitCleanup(
    val cleanupComplete: Boolean,
    val reason: String,
)

internal fun cleanupFptnRunnerAfterUnexpectedExit(
    reason: String,
    cleanup: () -> Unit,
): FptnUnexpectedExitCleanup = try {
    cleanup()
    FptnUnexpectedExitCleanup(cleanupComplete = true, reason = reason)
} catch (failure: Throwable) {
    DesktopApplicationExceptionLogging.recordCaught("FPTN", "Clean up after FPTN process exit", failure)
    FptnUnexpectedExitCleanup(cleanupComplete = false, reason = reason)
}

internal fun isFptnTunLost(
    isLinux: Boolean,
    currentSession: Boolean,
    sessionActive: Boolean,
    interfaceExists: Boolean,
): Boolean = isLinux && currentSession && sessionActive && !interfaceExists

internal class FptnStartAttemptCompletion {
    val future: CompletableFuture<FptnDesktopConnection.StartAttemptResult> = CompletableFuture()

    fun active() {
        future.complete(FptnDesktopConnection.StartAttemptResult.ACTIVE)
    }

    fun failed(cleanupLeaseRetained: Boolean) {
        future.complete(classifyFptnStartupFailure(cleanupLeaseRetained))
    }

    fun cancelled() {
        future.complete(FptnDesktopConnection.StartAttemptResult.CANCELLED)
    }

    fun notStarted() {
        future.complete(FptnDesktopConnection.StartAttemptResult.NOT_STARTED)
    }
}

internal fun readBoundedFptnEvent(reader: BufferedReader, maxLength: Int, availableOnly: Boolean = false): String? {
    require(maxLength >= 0)
    val result = StringBuilder(minOf(maxLength, 1024))
    while (true) {
        if (availableOnly && !reader.ready()) return null
        val next = reader.read()
        if (next == -1) return if (result.isEmpty()) null else result.toString()
        if (next == '\n'.code) return result.toString().removeSuffix("\r")
        require(result.length < maxLength) { "FPTN host runner event is too large" }
        result.append(next.toChar())
    }
}

internal fun <T> awaitFptnEvent(
    timeout: Long,
    unit: TimeUnit,
    cancelled: () -> Boolean = { false },
    read: () -> T,
): T {
    require(timeout > 0)
    val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-fptn-event-reader").apply { isDaemon = true }
    }
    try {
        val future = executor.submit<T> { read() }
        return waitForFptnEvent(future, unit.toNanos(timeout), cancelled)
    } catch (failure: InterruptedException) {
        Thread.currentThread().interrupt()
        throw failure
    } finally {
        executor.shutdownNow()
    }
}

private fun <T> waitForFptnEvent(
    future: java.util.concurrent.Future<T>,
    timeoutNanos: Long,
    cancelled: () -> Boolean,
): T {
    val started = System.nanoTime()
    while (true) {
        if (cancelled()) throw CancellationException("FPTN startup cancelled")
        val remaining = timeoutNanos - (System.nanoTime() - started)
        if (remaining <= 0) throw java.util.concurrent.TimeoutException("FPTN readiness timed out")
        try {
            return future.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(100)), TimeUnit.NANOSECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            // Recheck cancellation and the original deadline.
        } catch (failure: java.util.concurrent.ExecutionException) {
            throw failure.cause ?: failure
        }
    }
}

internal fun prependFptnRuntimePath(environment: MutableMap<String, String>, workspace: Path, windows: Boolean) {
    val key = if (windows) "PATH" else "LD_LIBRARY_PATH"
    val inherited = environment[key].orEmpty()
    // An empty LD_LIBRARY_PATH component would also search the current working directory.
    val separator = if (windows) ";" else ":"
    environment[key] = if (inherited.isEmpty()) workspace.toString() else "$workspace$separator$inherited"
}
