package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionProvider
import ru.ozero.desktop.vpn.linux.LinuxWarpSessionStarting
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlan
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.WindowsRouteSafety
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Dedicated host runtime boundary: the generic proxy/HEV controller does not own AWG sessions. */
class DesktopWarpConnection internal constructor(
    private val startupOutcomeProvider: ((DesktopWarpProfile, Boolean) -> StartupOutcome)? = null,
    private val startupOutcomeDecorator: ((DesktopWarpProfile, Boolean, StartupOutcome) -> StartupOutcome)? = null,
    private val egressStartupOutcomeProvider: ((DesktopWarpProfile, Boolean) -> StartupOutcome)? = null,
    private val windowsStartupStageReporter: (String) -> Unit = {},
    private val linuxScopedConnectorFactory: ((String, String) -> WarpTargetSocketConnector)? = null,
    private val linuxWarpSessionProviderFactory: (AtomicBoolean) -> LinuxWarpSessionStarting =
        ::LinuxWarpSessionProvider,
    private val cancelLinuxStart: (AtomicBoolean) -> Unit = {
        LinuxHelperSessionBroker.cancelPendingStartAsync(it)
    },
    private val windowsWarpSessionStarter:
    ((String, Boolean, Boolean, (String) -> Unit) -> WindowsNetworkBrokerClient.WindowsWarpBrokerSession)? = null,
    private val standaloneConsentObserver: ((Boolean) -> Unit)? = null,
    private val upstreamResolver: UpstreamBypassResolver? = null,
    private val trafficSampler: DesktopWarpTrafficSampler = DesktopWarpTrafficSampler(),
    private val trafficExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "ozero-desktop-warp-stats").apply { isDaemon = true }
    },
) : AutoCloseable {
    constructor() : this(
        startupOutcomeProvider = null,
        startupOutcomeDecorator = null,
        egressStartupOutcomeProvider = null,
        windowsStartupStageReporter = {},
        linuxWarpSessionProviderFactory = ::LinuxWarpSessionProvider,
        windowsWarpSessionStarter = null,
    )

    /** Immutable outcome for the initial connect attempt; later runtime failures stay in [Snapshot]. */
    sealed interface StartupAttemptResult {
        data object Active : StartupAttemptResult
        data object Cancelled : StartupAttemptResult
        data object FailedCleanupComplete : StartupAttemptResult
        data object FailedCleanupLeasePending : StartupAttemptResult
        data object NotStarted : StartupAttemptResult
    }

    internal sealed interface StartupOutcome {
        data class Started(
            val session: AutoCloseable,
            val interfaceName: String? = null,
            val upstreamHosts: List<String> = emptyList(),
            val peerHandshakeConfirmed: Boolean = false,
            val onExit: CompletionStage<Int>? = null,
            val routedSocksAllowed: Boolean = false,
            val routedSocksIpv4Only: Boolean = false,
            val dnsServers: List<String> = emptyList(),
        ) : StartupOutcome

        data class Failed(
            val failure: Throwable,
            val pendingCleanup: AutoCloseable? = null,
        ) : StartupOutcome
    }

    enum class State {
        STOPPED,
        STARTING,
        ACTIVE_UNVERIFIED,
        VERIFIED,
        STOPPING,
        FAILED,
    }

    data class Snapshot(
        val state: State,
        val operationPending: Boolean,
        val errorMessage: String?,
        val activeProfileName: String?,
        val peerHandshakeConfirmed: Boolean,
        val receivedBytes: Long?,
        val sentBytes: Long?,
        val diagnosticFailure: Throwable? = null,
        val sessionPresent: Boolean = false,
    )

    private enum class Operation { CONNECT, DISCONNECT }

    private val lock = Any()
    private val sessionState = DesktopWarpSessionState()
    private val platformStarter = DesktopWarpPlatformStarter(
        linuxWarpSessionProviderFactory, windowsWarpSessionStarter, windowsStartupStageReporter, upstreamResolver,
    )
    private val startupSelector = DesktopWarpStartupSelector(
        platformStarter, startupOutcomeProvider, startupOutcomeDecorator, egressStartupOutcomeProvider,
        standaloneConsentObserver,
    )
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-warp").apply { isDaemon = true }
    }

    @Volatile
    private var operation: Operation? = null

    private var cancelConnectRequested: AtomicBoolean? = null

    private var connectPublicationStarted = false

    private var exitCleanup: CompletableFuture<Unit>? = null
    private var closeTask: Future<Boolean>? = null

    @Volatile
    private var closed = false
    private var generation = 0L

    private var physicalNetworkChanged = false
    private var egressOnlySession = false

    private val routedSocksLease = DesktopWarpRoutedSocksLease(
        lock, { sessionState.session }, { sessionState.activeEgressTarget },
        ::isRoutedSocksLeaseActive, linuxScopedConnectorFactory,
    )

    private val trafficMonitor = DesktopWarpTrafficMonitor(
        lock, trafficSampler, trafficExecutor,
        isCurrent = { sampleGeneration ->
            generation == sampleGeneration && sessionState.state.isActive() && operation == null
        },
        publish = { publishSnapshot() },
    )

    private val startupPublisher = DesktopWarpStartupPublisher(
        lock, sessionState, routedSocksLease, trafficMonitor, trafficExecutor,
        { generation }, { attempt -> generation == attempt && operation == Operation.CONNECT }, ::onSessionExit,
    )

    data class VersionedSnapshot(val version: Long, val snapshot: Snapshot)

    private val _observedState = MutableStateFlow(VersionedSnapshot(0, snapshot()))
    val observedState: StateFlow<VersionedSnapshot> = _observedState.asStateFlow()

    private fun publishSnapshot() = synchronized(lock) {
        val previous = _observedState.value
        _observedState.value = VersionedSnapshot(previous.version + 1, snapshot())
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            state = sessionState.state,
            operationPending = operation != null,
            errorMessage = sessionState.errorMessage,
            activeProfileName = sessionState.activeProfileName,
            peerHandshakeConfirmed = sessionState.peerHandshakeConfirmed,
            receivedBytes = trafficMonitor.sample?.receivedBytes,
            sentBytes = trafficMonitor.sample?.sentBytes,
            diagnosticFailure = sessionState.diagnosticFailure,
            sessionPresent = hasSessionResources(),
        )
    }

    fun markVerified(): Boolean = synchronized(lock) {
        if (sessionState.state != State.ACTIVE_UNVERIFIED || operation != null || physicalNetworkChanged) {
            return@synchronized false
        }
        sessionState.state = State.VERIFIED
        publishSnapshot()
        true
    }

    internal data class WindowsProbeLease(
        val generation: Long,
        val interfaceName: String,
        val dnsServers: List<String>,
        val verify: () -> String,
    )

    internal fun windowsProbeLease(): WindowsProbeLease? = synchronized(lock) {
        val unavailable = sessionState.state != State.ACTIVE_UNVERIFIED || operation != null
        val invalidNetwork = physicalNetworkChanged || egressOnlySession
        if (unavailable || invalidNetwork) return@synchronized null
        val active = sessionState.session as? WindowsNetworkBrokerClient.WindowsWarpBrokerSession
            ?: return@synchronized null
        if (sessionState.activeProbeDnsServers.isEmpty()) return@synchronized null
        WindowsProbeLease(
            generation, active.interfaceName, sessionState.activeProbeDnsServers.toList(), active::verifyWarpLease,
        )
    }

    internal fun completeWindowsProbe(generation: Long, result: LinuxPolicyProbeResult): Boolean = synchronized(lock) {
        if (this.generation != generation) return@synchronized false
        val unavailable = sessionState.state != State.ACTIVE_UNVERIFIED || operation != null
        val invalidNetwork = physicalNetworkChanged || egressOnlySession
        if (unavailable || invalidNetwork) return@synchronized false
        sessionState.state = if (result is LinuxPolicyProbeResult.Verified) State.VERIFIED else State.ACTIVE_UNVERIFIED
        sessionState.errorMessage = (result as? LinuxPolicyProbeResult.Unavailable)?.message
        publishSnapshot()
        true
    }

    internal fun withCurrentWindowsVerifiedProbe(generation: Long, action: () -> Unit): Boolean = synchronized(lock) {
        if (this.generation != generation) return@synchronized false
        val unavailable = sessionState.state != State.VERIFIED || operation != null
        if (unavailable || physicalNetworkChanged) return@synchronized false
        action()
        true
    }

    /** Returns the current generation only while a WARP session is active. */
    internal fun activeNetworkGuardGeneration(): Long? = synchronized(lock) {
        generation.takeIf { sessionState.state.isActive() && operation == null && !egressOnlySession }
    }

    /** Network evidence belongs to one session; stale observers cannot change a newer connection. */
    internal fun markPhysicalNetworkChanged(expectedGeneration: Long): Boolean = synchronized(lock) {
        if (generation != expectedGeneration || !sessionState.state.isActive() || operation != null) {
            return@synchronized false
        }
        if (egressOnlySession) return@synchronized false
        if (physicalNetworkChanged) return@synchronized true
        physicalNetworkChanged = true
        sessionState.state = State.ACTIVE_UNVERIFIED
        sessionState.errorMessage = "Сеть изменилась. Отключите и подключите WARP снова для повторной проверки."
        sessionState.diagnosticFailure = IllegalStateException(sessionState.errorMessage)
        publishSnapshot()
        true
    }

    fun connect(
        profile: DesktopWarpProfile,
        profileName: String,
        bypassLan: Boolean = false,
        ipv6Enabled: Boolean = true,
        consentHandover: Boolean = false,
    ): CompletableFuture<StartupAttemptResult> =
        connectInternal(
            profile, profileName, bypassLan, egressOnly = false,
            consentHandover = consentHandover, ipv6Enabled = ipv6Enabled,
        )

    internal fun connectEgressOnly(
        profile: DesktopWarpProfile,
        profileName: String,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        policyGroupId: String? = null,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
    ): CompletableFuture<StartupAttemptResult> =
        connectInternal(
            profile, profileName, bypassLan = false, egressOnly = true,
            consentHandover = consentHandover, ipv6Enabled = ipv6Enabled, policyGroupId = policyGroupId,
            handoverIdentity = handoverIdentity,
        )

    fun egressTarget(): DesktopWarpEgressTarget? = sessionState.activeEgressTarget

    internal fun fullLinuxFallbackIpv6Available(): Boolean = synchronized(lock) {
        routedSocksLease.fullFallbackIpv6Available()
    }

    private fun hasSessionResources(): Boolean =
        sessionState.session != null || routedSocksLease.hasResources() || sessionState.activeEgressTarget != null

    private fun canRetryFailure(): Boolean = sessionState.state == State.FAILED && !hasSessionResources()

    fun clearRecoverableFailure() = synchronized(lock) {
        if (closed || operation != null || !canRetryFailure()) return@synchronized
        sessionState.state = State.STOPPED
        sessionState.errorMessage = null
        sessionState.diagnosticFailure = null
        sessionState.activeProfileName = null
        routedSocksLease.allowed = false
        sessionState.peerHandshakeConfirmed = false
        sessionState.activeEgressTarget = null
        trafficMonitor.clear()
        publishSnapshot()
    }

    /** Opens the WARP-only loopback SOCKS endpoint for an explicitly opted-in desktop engine. */
    internal fun createRoutedSocksConfig(
        baseJson: String,
        fullLinuxFallback: Boolean = false,
    ): String = routedSocksLease.createConfig(baseJson, fullLinuxFallback)

    private fun isRoutedSocksLeaseActive(): Boolean {
        val current = sessionState.session
        val egressTarget = sessionState.activeEgressTarget
        return sessionState.state.isActive() &&
            operation == null &&
            current != null &&
            !closed &&
            (routedSocksLease.allowed || egressTarget?.ready == true) &&
            ((current as? LinuxWarpSessionProvider.LinuxWarpSession)?.isAlive() ?: true)
    }

    private fun connectInternal(
        profile: DesktopWarpProfile,
        profileName: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        policyGroupId: String? = null,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
    ): CompletableFuture<StartupAttemptResult> {
        synchronized(lock) {
            val cleanFailureCanRetry = canRetryFailure()
            val ownerBusy = closed || operation != null || hasSessionResources()
            if (ownerBusy || (sessionState.state != State.STOPPED && !cleanFailureCanRetry)) {
                return CompletableFuture.completedFuture(StartupAttemptResult.NotStarted)
            }
            val startupResult = CompletableFuture<StartupAttemptResult>()
            operation = Operation.CONNECT
            val cancellation = AtomicBoolean()
            cancelConnectRequested = cancellation
            connectPublicationStarted = false
            sessionState.state = State.STARTING
            sessionState.errorMessage = null
            sessionState.diagnosticFailure = null
            sessionState.peerHandshakeConfirmed = false
            sessionState.activeEgressTarget = null
            sessionState.activeProfileName = profileName
            physicalNetworkChanged = false
            sessionState.activeProbeDnsServers = emptyList()
            egressOnlySession = egressOnly
            val sessionGeneration = ++generation
            publishSnapshot()
            executor.execute {
                var result: StartupAttemptResult = StartupAttemptResult.FailedCleanupComplete
                try {
                    val startupOutcome = startupSelector.start(
                        profile, bypassLan, egressOnly, consentHandover, ipv6Enabled, policyGroupId,
                        handoverIdentity, cancellation,
                    )
                    val shouldCancelPublication = synchronized(lock) {
                        val currentAttempt = startupPublisher.ownsConnect(sessionGeneration) &&
                            !connectPublicationStarted
                        if (currentAttempt && !cancellation.get()) {
                            connectPublicationStarted = true
                        }
                        currentAttempt && cancellation.get()
                    }
                    result = if (shouldCancelPublication) {
                        startupPublisher.cancelPublication(sessionGeneration, startupOutcome, result)
                    } else {
                        startupPublisher.publishStartup(
                            sessionGeneration, startupOutcome, egressOnly, profile, ipv6Enabled, result,
                        )
                    }
                } catch (failure: Throwable) {
                    result = startupPublisher.handleConnectFailure(sessionGeneration, failure, result)
                } finally {
                    synchronized(lock) {
                        if (startupPublisher.ownsConnect(sessionGeneration)) {
                            operation = null
                            cancelConnectRequested = null
                            connectPublicationStarted = false
                            publishSnapshot()
                        }
                    }
                }
                startupResult.complete(result)
            }
            return startupResult
        }
    }

    fun cancelConnect(): Boolean {
        val cancellation = synchronized(lock) {
            if (operation != Operation.CONNECT || sessionState.state != State.STARTING || connectPublicationStarted) {
                return@synchronized null
            }
            cancelConnectRequested?.also { it.set(true) }
        }
        if (cancellation != null) cancelLinuxStart(cancellation)
        return cancellation != null
    }

    fun disconnect() {
        synchronized(lock) {
            val alreadyStopped = !hasSessionResources() && sessionState.state == State.STOPPED
            if (closed || operation != null || alreadyStopped) return
            beginDisconnect()
            executor.execute { stopSession() }
        }
    }

    /** Atomically refuse takeover cleanup for an ended or replaced full-tunnel session. */
    internal fun disconnectActiveNetworkGeneration(expectedGeneration: Long, stillCurrent: () -> Boolean): Boolean =
        synchronized(lock) {
            if (closed || operation != null || !sessionState.state.isActive()) return@synchronized false
            if (egressOnlySession || generation != expectedGeneration) return@synchronized false
            if (!hasSessionResources()) return@synchronized false
            if (!stillCurrent()) return@synchronized false
            beginDisconnect()
            executor.execute { stopSession() }
            true
        }

    internal fun closeEgressSession() {
        synchronized(lock) {
            if (!hasSessionResources()) return
            check(!closed && operation == null) { "A WARP session operation is already in progress." }
            beginDisconnect()
        }
        stopSession()
        synchronized(lock) {
            if (hasSessionResources()) {
                throw IllegalStateException("Could not clean up the WARP egress lease.", sessionState.diagnosticFailure)
            }
        }
    }

    private fun beginDisconnect() {
        operation = Operation.DISCONNECT
        sessionState.state = State.STOPPING
        sessionState.errorMessage = null
        sessionState.diagnosticFailure = null
        publishSnapshot()
    }

    fun stopAndClose(): Boolean {
        var cancellation: AtomicBoolean? = null
        val stopTask = synchronized(lock) {
            closeTask?.let { return@synchronized it }
            if (closed) return true
            closed = true
            if (operation == Operation.CONNECT && sessionState.state == State.STARTING && !connectPublicationStarted) {
                cancellation = cancelConnectRequested?.also { it.set(true) }
            }
            if (operation == null &&
                sessionState.state == State.STOPPED &&
                !hasSessionResources()
            ) {
                trafficMonitor.clear()
                sessionState.peerHandshakeConfirmed = false
                sessionState.activeProfileName = null
                return@synchronized null
            }
            executor.submit<Boolean> {
                synchronized(lock) { beginDisconnect() }
                stopSession()
            }.also { closeTask = it }
        }
        cancellation?.let(cancelLinuxStart)
        if (stopTask == null) {
            shutdownDesktopWarpExecutors(executor, trafficExecutor, STOP_WAIT_SECONDS)
            return true
        }
        val (stopped, completed) = awaitDesktopWarpStop(stopTask)
        if (stopped) {
            shutdownDesktopWarpExecutors(executor, trafficExecutor, STOP_WAIT_SECONDS)
        } else if (completed) {
            synchronized(lock) {
                if (closeTask === stopTask) {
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

    private fun stopSession(): Boolean {
        return try {
            awaitExitCleanup()
            routedSocksLease.closePendingStartup()
            routedSocksLease.closeServer()
            val current = sessionState.session
            if (current != null) current.close()
            synchronized(lock) {
                sessionState.session = null
                routedSocksLease.releaseAfterStop()
            }
            trafficMonitor.clear()
            sessionState.peerHandshakeConfirmed = false
            sessionState.activeEgressTarget = null
            sessionState.activeProfileName = null
            sessionState.state = State.STOPPED
            sessionState.errorMessage = null
            true
        } catch (failure: Throwable) {
            sessionState.state = State.FAILED
            sessionState.errorMessage = safeWarpStopError()
            sessionState.diagnosticFailure = failure
            false
        } finally {
            synchronized(lock) {
                operation = null
                publishSnapshot()
            }
        }
    }

    private fun onSessionExit(generationAtStart: Long, exitCode: Int?, failure: Throwable?) {
        val cleanup = CompletableFuture<Unit>()
        val server = synchronized(lock) {
            if (generation != generationAtStart || !sessionState.state.isActive()) return
            sessionState.state = State.FAILED
            val server = routedSocksLease.revokeForExit()
            exitCleanup = cleanup
            server
        }
        val cleanupFailed = runCatching {
            routedSocksLease.closePendingStartup()
            server?.close()
        }.isFailure
        synchronized(lock) {
            if (!cleanupFailed) routedSocksLease.clearClosedServer(server)
            exitCleanup = null
            cleanup.complete(Unit)
            if (generation != generationAtStart ||
                sessionState.state == State.STOPPING ||
                sessionState.state == State.STOPPED
            ) {
                return
            }
            trafficMonitor.clear()
            sessionState.peerHandshakeConfirmed = false
            sessionState.activeEgressTarget = null
            routedSocksLease.retainAfterExit(server, cleanupFailed)
            sessionState.state = State.FAILED
            sessionState.errorMessage = if (
                sessionState.session is WindowsNetworkBrokerClient.WindowsWarpBrokerSession
            ) {
                "Потеряна связь со службой WARP в Windows. Трафик может идти без VPN. " +
                    "Нажмите «Отключить» и подключитесь заново."
            } else if (failure == null && exitCode == 0) {
                "The Linux WARP helper stopped unexpectedly. Routes remain fail-closed until Disconnect succeeds."
            } else {
                "The Linux WARP runtime exited unexpectedly. Routes remain fail-closed until Disconnect succeeds."
            }
            sessionState.diagnosticFailure = failure ?: IllegalStateException(sessionState.errorMessage)
            if (cleanupFailed && sessionState.session !is WindowsNetworkBrokerClient.WindowsWarpBrokerSession) {
                sessionState.errorMessage =
                    "The WARP SOCKS relay could not be stopped. Routes remain fail-closed until cleanup succeeds."
            }
            publishSnapshot()
        }
    }

    private fun awaitExitCleanup() {
        val cleanup = synchronized(lock) { exitCleanup }
        cleanup?.join()
    }

    private fun State.isActive(): Boolean = this == State.ACTIVE_UNVERIFIED || this == State.VERIFIED

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
    }
}

internal fun hasFullWarpSocksIpv6Capability(
    resolved: DesktopWarpRoutePlan,
    linux: Boolean,
    ipv6Enabled: Boolean,
): Boolean = if (linux && resolved.routePlan.egressOnly) {
    ipv6Enabled &&
        resolved.routePlan.addresses.any { ':' in it } &&
        DesktopWarpRoutePlanFactory.egressAddresses(resolved.config, ipv6Enabled).any { ':' in it }
} else {
    hasFullWarpIpv6Route(resolved.routePlan)
}

private fun hasFullWarpIpv6Route(routePlan: RoutePlan): Boolean =
    routePlan.addresses.any { ':' in it } && routePlan.tunnelRoutes.containsAll(listOf("::/1", "8000::/1"))

internal fun shouldEnableLinuxWarpSocks(routePlan: RoutePlan): Boolean =
    !routePlan.egressOnly &&
        !routePlan.bypassLan &&
        routePlan.addresses.any { ':' !in it } &&
        WindowsRouteSafety.isFullIPv4Tunnel(routePlan)

internal fun shouldEnableWindowsWarpSocks(routePlan: RoutePlan): Boolean =
    !routePlan.egressOnly &&
        !routePlan.bypassLan &&
        routePlan.addresses.any { !it.contains(':') } &&
        WindowsRouteSafety.isFullIPv4Tunnel(routePlan) &&
        routePlan.warpTelegramRoutes.isNotEmpty() &&
        routePlan.warpTelegramRoutes.all { it.interfaceName == routePlan.interfaceName }
