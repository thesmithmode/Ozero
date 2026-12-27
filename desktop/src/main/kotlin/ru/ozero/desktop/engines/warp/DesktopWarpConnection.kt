package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.vpn.linux.linuxHelperInstallHint
import ru.ozero.desktop.vpn.linux.LinuxWarpRelayStartupFailure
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
import ru.ozero.desktop.vpn.windows.WindowsScopedWarpSocketConnector
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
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
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-warp").apply { isDaemon = true }
    }

    @Volatile
    private var state = State.STOPPED

    @Volatile
    private var operation: Operation? = null

    private var cancelConnectRequested: AtomicBoolean? = null

    private var connectPublicationStarted = false

    @Volatile
    private var errorMessage: String? = null

    @Volatile
    private var diagnosticFailure: Throwable? = null

    @Volatile
    private var session: AutoCloseable? = null

    @Volatile
    private var routedSocksAllowed = false

    @Volatile
    private var routedSocksIpv4Only = false

    @Volatile
    private var routedSocksServer: WarpRoutedSocksServer? = null
    private var pendingRoutedSocksStartup: AutoCloseable? = null
    private var routedSocksFullFallback = false
    private var exitCleanup: CompletableFuture<Unit>? = null
    private var closeTask: Future<Boolean>? = null
    private var trafficTask: ScheduledFuture<*>? = null

    @Volatile
    private var trafficSample: DesktopWarpTrafficSample? = null

    @Volatile
    private var peerHandshakeConfirmed = false

    @Volatile
    private var activeProfileName: String? = null

    @Volatile
    private var closed = false
    private var generation = 0L

    @Volatile
    private var activeEgressTarget: DesktopWarpEgressTarget? = null

    private var physicalNetworkChanged = false
    private var egressOnlySession = false

    data class VersionedSnapshot(val version: Long, val snapshot: Snapshot)

    private val _observedState = MutableStateFlow(VersionedSnapshot(0, snapshot()))
    val observedState: StateFlow<VersionedSnapshot> = _observedState.asStateFlow()

    private fun publishSnapshot() = synchronized(lock) {
        val previous = _observedState.value
        _observedState.value = VersionedSnapshot(previous.version + 1, snapshot())
    }

    fun snapshot(): Snapshot = synchronized(lock) {
        Snapshot(
            state = state,
            operationPending = operation != null,
            errorMessage = errorMessage,
            activeProfileName = activeProfileName,
            peerHandshakeConfirmed = peerHandshakeConfirmed,
            receivedBytes = trafficSample?.receivedBytes,
            sentBytes = trafficSample?.sentBytes,
            diagnosticFailure = diagnosticFailure,
            sessionPresent = hasSessionResources(),
        )
    }

    fun markVerified(): Boolean = synchronized(lock) {
        if (state != State.ACTIVE_UNVERIFIED || operation != null || physicalNetworkChanged) return@synchronized false
        state = State.VERIFIED
        publishSnapshot()
        true
    }

    internal data class WindowsProbeLease(
        val generation: Long,
        val interfaceName: String,
        val dnsServers: List<String>,
        val verify: () -> String,
    )

    private var activeProbeDnsServers: List<String> = emptyList()

    internal fun windowsProbeLease(): WindowsProbeLease? = synchronized(lock) {
        val unavailable = state != State.ACTIVE_UNVERIFIED || operation != null
        val invalidNetwork = physicalNetworkChanged || egressOnlySession
        if (unavailable || invalidNetwork) return@synchronized null
        val active = session as? WindowsNetworkBrokerClient.WindowsWarpBrokerSession ?: return@synchronized null
        if (activeProbeDnsServers.isEmpty()) return@synchronized null
        WindowsProbeLease(generation, active.interfaceName, activeProbeDnsServers.toList(), active::verifyWarpLease)
    }

    internal fun completeWindowsProbe(generation: Long, result: LinuxPolicyProbeResult): Boolean = synchronized(lock) {
        if (this.generation != generation) return@synchronized false
        val unavailable = state != State.ACTIVE_UNVERIFIED || operation != null
        val invalidNetwork = physicalNetworkChanged || egressOnlySession
        if (unavailable || invalidNetwork) return@synchronized false
        state = if (result is LinuxPolicyProbeResult.Verified) State.VERIFIED else State.ACTIVE_UNVERIFIED
        errorMessage = (result as? LinuxPolicyProbeResult.Unavailable)?.message
        publishSnapshot()
        true
    }

    internal fun withCurrentWindowsVerifiedProbe(generation: Long, action: () -> Unit): Boolean = synchronized(lock) {
        if (this.generation != generation) return@synchronized false
        val unavailable = state != State.VERIFIED || operation != null
        if (unavailable || physicalNetworkChanged) return@synchronized false
        action()
        true
    }

    /** Returns the current generation only while a WARP session is active. */
    internal fun activeNetworkGuardGeneration(): Long? = synchronized(lock) {
        generation.takeIf { state.isActive() && operation == null && !egressOnlySession }
    }

    /** Network evidence belongs to one session; stale observers cannot change a newer connection. */
    internal fun markPhysicalNetworkChanged(expectedGeneration: Long): Boolean = synchronized(lock) {
        if (generation != expectedGeneration || !state.isActive() || operation != null) return@synchronized false
        if (egressOnlySession) return@synchronized false
        if (physicalNetworkChanged) return@synchronized true
        physicalNetworkChanged = true
        state = State.ACTIVE_UNVERIFIED
        errorMessage = "Сеть изменилась. Отключите и подключите WARP снова для повторной проверки."
        diagnosticFailure = IllegalStateException(errorMessage)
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

    fun egressTarget(): DesktopWarpEgressTarget? = activeEgressTarget

    internal fun fullLinuxFallbackIpv6Available(): Boolean = synchronized(lock) {
        activeEgressTarget != null &&
            routedSocksServer?.isClosed() == false &&
            routedSocksFullFallback &&
            !routedSocksIpv4Only
    }

    private fun ownsConnect(attempt: Long): Boolean = generation == attempt && operation == Operation.CONNECT

    private fun hasSessionResources(): Boolean =
        session != null || routedSocksServer != null || pendingRoutedSocksStartup != null || activeEgressTarget != null

    private fun canRetryFailure(): Boolean = state == State.FAILED && !hasSessionResources()

    fun clearRecoverableFailure() = synchronized(lock) {
        if (closed || operation != null || !canRetryFailure()) return@synchronized
        state = State.STOPPED
        errorMessage = null
        diagnosticFailure = null
        activeProfileName = null
        routedSocksAllowed = false
        peerHandshakeConfirmed = false
        activeEgressTarget = null
        clearTrafficSample()
        publishSnapshot()
    }

    /** Opens the WARP-only loopback SOCKS endpoint for an explicitly opted-in desktop engine. */
    internal fun createRoutedSocksConfig(
        baseJson: String,
        fullLinuxFallback: Boolean = false,
    ): String = synchronized(lock) {
        check(isRoutedSocksLeaseActive()) { "An active WARP route lease is required for WARP SOCKS." }
        check(pendingRoutedSocksStartup == null) { "Stop must finish the previous WARP relay cleanup first." }
        val existingServer = routedSocksServer
        if (existingServer?.isClosed() == false) {
            check(routedSocksFullFallback == fullLinuxFallback) {
                "Stop the previous WARP SOCKS relay before changing its scope."
            }
        }
        if (fullLinuxFallback) {
            check(System.getProperty("os.name").startsWith("Linux", ignoreCase = true) && activeEgressTarget != null) {
                "Full WARP fallback requires an owned Linux egress-only adapter."
            }
        }
        if (existingServer?.isClosed() == true) {
            existingServer.close()
            routedSocksServer = null
        }
        val server = routedSocksServer ?: run {
            val targetConnector = try {
                createRoutedSocksConnector(fullLinuxFallback)
            } catch (failure: LinuxWarpRelayStartupFailure) {
                pendingRoutedSocksStartup = failure.pendingCleanup
                throw failure
            }
            val created = try {
                WarpRoutedSocksServer(
                    ::isRoutedSocksLeaseActive,
                    warpTargetSocketConnector = targetConnector,
                    onConfirmedWarpUdp = {
                        ru.ozero.enginescore.RouteLogs.buffer.record(
                            ru.ozero.enginescore.RouteNetwork.UDP,
                            ru.ozero.enginescore.RoutePath.PROXY,
                            ru.ozero.enginescore.RouteOutbound.WARP,
                        )
                    },
                    onConfirmedWarpTcp = {
                        ru.ozero.enginescore.RouteLogs.buffer.record(
                            ru.ozero.enginescore.RouteNetwork.TCP,
                            ru.ozero.enginescore.RoutePath.PROXY,
                            ru.ozero.enginescore.RouteOutbound.WARP,
                        )
                    },
                    // The legacy scoped connector remains IPv4-only. Egress
                    // family capability is advertised only to the explicit full relay.
                    ipv4Only = routedSocksIpv4Only || (activeEgressTarget != null && !fullLinuxFallback),
                )
            } catch (failure: Throwable) {
                if (targetConnector != null) {
                    runCatching(targetConnector::close).onFailure { cleanupFailure ->
                        pendingRoutedSocksStartup = targetConnector
                        if (cleanupFailure !== failure) failure.addSuppressed(cleanupFailure)
                    }
                }
                throw failure
            }
            routedSocksServer = created
            routedSocksFullFallback = fullLinuxFallback
            created
        }
        server.start().applyToEngineConfig(baseJson)
    }

    private fun createRoutedSocksConnector(fullLinuxFallback: Boolean): WarpTargetSocketConnector? = when {
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true) -> {
            val target = activeEgressTarget
                ?: error("A verified WARP adapter is required for WARP SOCKS on Windows.")
            WindowsScopedWarpSocketConnector(target.interfaceName)
        }
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true) &&
            activeEgressTarget != null -> {
            val target = activeEgressTarget
                ?: error("A verified Linux WARP adapter is required for scoped egress routing.")
            check(session is LinuxWarpSessionProvider.LinuxWarpSession) {
                "A live Linux WARP session is required for scoped egress routing."
            }
            check(target.addresses.any { ':' !in it }) {
                "WARP SOCKS requires a complete IPv4 WARP peer route."
            }
            val parentLeaseId = target.parentHelperLeaseId
                ?: error("The Linux WARP route lease is unavailable for scoped egress.")
            if (fullLinuxFallback) {
                LinuxWarpFullSocksConnector(parentLeaseId, target.interfaceName, !routedSocksIpv4Only)
            } else {
                checkNotNull(linuxScopedConnectorFactory) { "A scoped WARP connector is unavailable." }
                    .invoke(parentLeaseId, target.interfaceName)
            }
        }
        else -> null
    }

    private fun isRoutedSocksLeaseActive(): Boolean {
        val current = session
        val egressTarget = activeEgressTarget
        return state.isActive() &&
            operation == null &&
            current != null &&
            !closed &&
            (routedSocksAllowed || egressTarget?.ready == true) &&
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
            if (ownerBusy || (state != State.STOPPED && !cleanFailureCanRetry)) {
                return CompletableFuture.completedFuture(StartupAttemptResult.NotStarted)
            }
            val startupResult = CompletableFuture<StartupAttemptResult>()
            operation = Operation.CONNECT
            val cancellation = AtomicBoolean()
            cancelConnectRequested = cancellation
            connectPublicationStarted = false
            state = State.STARTING
            errorMessage = null
            diagnosticFailure = null
            peerHandshakeConfirmed = false
            activeEgressTarget = null
            activeProfileName = profileName
            physicalNetworkChanged = false
            activeProbeDnsServers = emptyList()
            egressOnlySession = egressOnly
            val sessionGeneration = ++generation
            publishSnapshot()
            executor.execute {
                var result: StartupAttemptResult = StartupAttemptResult.FailedCleanupComplete
                try {
                    val startupOutcome = startOutcome(
                        profile, bypassLan, egressOnly, consentHandover, ipv6Enabled, policyGroupId,
                        handoverIdentity, cancellation,
                    )
                    val shouldCancelPublication = synchronized(lock) {
                        val currentAttempt = ownsConnect(sessionGeneration) &&
                            !connectPublicationStarted
                        if (currentAttempt && !cancellation.get()) {
                            connectPublicationStarted = true
                        }
                        currentAttempt && cancellation.get()
                    }
                    result = if (shouldCancelPublication) {
                        cancelPublication(sessionGeneration, startupOutcome, result)
                    } else {
                        publishStartup(sessionGeneration, startupOutcome, egressOnly, profile, ipv6Enabled, result)
                    }
                } catch (failure: Throwable) {
                    result = handleConnectFailure(sessionGeneration, failure, result)
                } finally {
                    synchronized(lock) {
                        if (ownsConnect(sessionGeneration)) {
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

    private fun handleConnectFailure(
        sessionGeneration: Long,
        failure: Throwable,
        previous: StartupAttemptResult,
    ): StartupAttemptResult {
        val uncommittedSession = synchronized(lock) {
            if (!ownsConnect(sessionGeneration)) {
                null
            } else {
                session.also { session = null }
            }
        }
        val cleaned = uncommittedSession != null && runCatching { uncommittedSession.close() }.isSuccess
        return synchronized(lock) {
            if (ownsConnect(sessionGeneration)) {
                diagnosticFailure = failure
                routedSocksAllowed = false
                peerHandshakeConfirmed = false
                activeEgressTarget = null
                clearTrafficSample()
                if (cleaned || uncommittedSession == null) {
                    activeProfileName = null
                    errorMessage = safeError(failure)
                    state = State.STOPPED
                    return@synchronized StartupAttemptResult.FailedCleanupComplete
                } else {
                    session = uncommittedSession
                    errorMessage = safeStopError()
                    state = State.FAILED
                    return@synchronized StartupAttemptResult.FailedCleanupLeasePending
                }
            } else {
                previous
            }
        }
    }

    private fun startOutcome(
        profile: DesktopWarpProfile,
        bypassLan: Boolean,
        egressOnly: Boolean,
        consentHandover: Boolean,
        ipv6Enabled: Boolean,
        policyGroupId: String?,
        handoverIdentity: LinuxRouteHandoverIdentity?,
        cancellation: AtomicBoolean,
    ): StartupOutcome = if (egressOnly) {
        egressStartupOutcomeProvider?.invoke(profile, consentHandover)
            ?: startPlatformSession(
                profile,
                bypassLan = false,
                egressOnly = true,
                consentHandover = consentHandover,
                ipv6Enabled = ipv6Enabled,
                policyGroupId = policyGroupId,
                handoverIdentity = handoverIdentity,
                cancellation = cancellation,
            )
    } else {
        standaloneConsentObserver?.invoke(consentHandover)
        val outcome = startupOutcomeProvider?.invoke(profile, bypassLan)
            ?: startPlatformSession(
                profile,
                bypassLan,
                consentHandover = consentHandover,
                ipv6Enabled = ipv6Enabled,
                cancellation = cancellation,
            )
        startupOutcomeDecorator?.invoke(profile, bypassLan, outcome) ?: outcome
    }

    private fun cancelPublication(
        sessionGeneration: Long,
        startupOutcome: StartupOutcome,
        previous: StartupAttemptResult,
    ): StartupAttemptResult {
        var result = previous
        val cleanup = when (startupOutcome) {
            is StartupOutcome.Started -> startupOutcome.session
            is StartupOutcome.Failed -> startupOutcome.pendingCleanup
        }
        val cleanupFailure = cleanup?.let { resource ->
            runCatching { resource.close() }.exceptionOrNull()
        }
        synchronized(lock) {
            if (ownsConnect(sessionGeneration)) {
                routedSocksAllowed = false
                peerHandshakeConfirmed = false
                activeEgressTarget = null
                clearTrafficSample()
                if (cleanupFailure == null) {
                    session = null
                    activeProfileName = null
                    errorMessage = null
                    diagnosticFailure = null
                    state = State.STOPPED
                    result = StartupAttemptResult.Cancelled
                } else {
                    session = cleanup
                    errorMessage = safeStopError()
                    diagnosticFailure = cleanupFailure
                    state = State.FAILED
                    result = StartupAttemptResult.FailedCleanupLeasePending
                }
            }
        }
        return result
    }

    private fun publishStartup(
        sessionGeneration: Long,
        startupOutcome: StartupOutcome,
        egressOnly: Boolean,
        profile: DesktopWarpProfile,
        ipv6Enabled: Boolean,
        previous: StartupAttemptResult,
    ): StartupAttemptResult = when (startupOutcome) {
        is StartupOutcome.Started -> publishStarted(
            sessionGeneration, startupOutcome, egressOnly, profile, ipv6Enabled, previous,
        )
        is StartupOutcome.Failed -> publishFailed(sessionGeneration, startupOutcome, previous)
    }

    private fun publishStarted(
        sessionGeneration: Long,
        outcome: StartupOutcome.Started,
        egressOnly: Boolean,
        profile: DesktopWarpProfile,
        ipv6Enabled: Boolean,
        previous: StartupAttemptResult,
    ): StartupAttemptResult = synchronized(lock) {
        if (!ownsConnect(sessionGeneration)) return@synchronized previous
        session = outcome.session
        activeProbeDnsServers = outcome.dnsServers.toList()
        routedSocksAllowed = outcome.routedSocksAllowed
        routedSocksIpv4Only = outcome.routedSocksIpv4Only
        peerHandshakeConfirmed = outcome.peerHandshakeConfirmed
        if (egressOnly) {
            val interfaceName = outcome.interfaceName
                ?: throw IllegalStateException("WARP egress interface identity was not reported")
            activeEgressTarget = DesktopWarpEgressTarget(
                interfaceName = interfaceName,
                mtu = profile.config.mtu,
                addresses = DesktopWarpRoutePlanFactory.egressAddresses(profile.config, ipv6Enabled),
                upstreamHosts = outcome.upstreamHosts,
                parentHelperLeaseId = (outcome.session as? LinuxWarpSessionProvider.LinuxWarpSession)?.helperLeaseId,
                ready = true,
                peerHandshakeConfirmed = outcome.peerHandshakeConfirmed,
                exitSignal = outcome.onExit ?: (outcome.session as? LinuxWarpSessionProvider.LinuxWarpSession)?.onExit,
            )
        }
        state = State.ACTIVE_UNVERIFIED
        observeStartupExit(sessionGeneration, outcome)
        if (state.isActive()) outcome.interfaceName?.let(::startTrafficSampling)
        if (!state.isActive() || (egressOnly && activeEgressTarget == null)) {
            StartupAttemptResult.FailedCleanupLeasePending
        } else {
            StartupAttemptResult.Active
        }
    }

    private fun observeStartupExit(sessionGeneration: Long, outcome: StartupOutcome.Started) {
        val linuxSession = outcome.session as? LinuxWarpSessionProvider.LinuxWarpSession
        if (linuxSession != null && (outcome.onExit == null || outcome.onExit === linuxSession.onExit)) {
            linuxSession.observeExit { exitCode, failure ->
                onSessionExit(sessionGeneration, exitCode, failure)
            }
        } else {
            val windows = outcome.session as? WindowsNetworkBrokerClient.WindowsWarpBrokerSession
            val exit = outcome.onExit ?: windows?.observeExit(trafficExecutor)
            exit?.whenComplete { exitCode, failure ->
                onSessionExit(sessionGeneration, exitCode, failure)
            }
        }
    }

    private fun publishFailed(
        sessionGeneration: Long,
        outcome: StartupOutcome.Failed,
        previous: StartupAttemptResult,
    ): StartupAttemptResult = synchronized(lock) {
        if (!ownsConnect(sessionGeneration)) return@synchronized previous
        routedSocksAllowed = false
        peerHandshakeConfirmed = false
        activeEgressTarget = null
        if (outcome.pendingCleanup != null) {
            session = outcome.pendingCleanup
            errorMessage = safeStopError()
        } else {
            activeProfileName = null
            errorMessage = safeError(outcome.failure)
        }
        diagnosticFailure = outcome.failure
        state = State.FAILED
        if (outcome.pendingCleanup == null) {
            StartupAttemptResult.FailedCleanupComplete
        } else {
            StartupAttemptResult.FailedCleanupLeasePending
        }
    }

    fun cancelConnect(): Boolean {
        val cancellation = synchronized(lock) {
            if (operation != Operation.CONNECT || state != State.STARTING || connectPublicationStarted) {
                return@synchronized null
            }
            cancelConnectRequested?.also { it.set(true) }
        }
        if (cancellation != null) cancelLinuxStart(cancellation)
        return cancellation != null
    }

    private fun startPlatformSession(
        profile: DesktopWarpProfile,
        bypassLan: Boolean,
        egressOnly: Boolean = false,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        policyGroupId: String? = null,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
        cancellation: AtomicBoolean,
    ): StartupOutcome {
        var linuxProvider: LinuxWarpSessionStarting? = null
        return try {
            val platform = currentPlatform()
            val linux = platform == HostPlatform.LINUX
            reportWindowsStartupStage("route-plan-build-started")
            val resolved = DesktopWarpRoutePlanFactory.createWithResolver(
                profile.config,
                upstreamResolver ?: UpstreamBypassResolver(),
                DesktopWarpRoutePlanFactory.Options(linux, bypassLan, egressOnly, ipv6Enabled),
            )
            reportWindowsStartupStage("route-plan-built")
            val runtimeProfile = ru.ozero.enginewarp.WarpIniBuilder.build(resolved.config)
            reportWindowsStartupStage("runtime-config-built")
            val active = when (platform) {
                HostPlatform.LINUX -> linuxWarpSessionProviderFactory(cancellation).also {
                    // A stop during endpoint resolution has no pending broker lease to cancel yet.
                    if (cancellation.get()) {
                        return StartupOutcome.Failed(CancellationException("Linux WARP startup was cancelled"))
                    }
                    linuxProvider = it
                }.startWithCandidates(
                    configIni = runtimeProfile,
                    routePlan = resolved.routePlan.copy(
                        consentHandover = consentHandover,
                        policyGroupId = policyGroupId,
                        handoverIdentity = handoverIdentity,
                    ),
                    dnsServers = resolved.config.dnsServers,
                    peerEndpoints = resolved.peerEndpointCandidates,
                )
                HostPlatform.WINDOWS -> (
                    windowsWarpSessionStarter ?: { config, bypass, egress, stage ->
                        WindowsNetworkBrokerClient.shared.startWarpSession(
                            config, bypass, egress, consentHandover, stage,
                        )
                    }
                    )(runtimeProfile, bypassLan, egressOnly, ::reportWindowsStartupStage)
                HostPlatform.UNSUPPORTED -> throw UnsupportedOperationException(
                    "The AmneziaWG desktop runtime supports Linux and Windows x64 only.",
                )
            }
            val linuxSession = active as? LinuxWarpSessionProvider.LinuxWarpSession
            StartupOutcome.Started(
                session = active,
                interfaceName = (active as? WindowsNetworkBrokerClient.WindowsWarpBrokerSession)?.interfaceName
                    ?: resolved.interfaceName,
                upstreamHosts = resolved.upstreamHosts,
                dnsServers = resolved.config.dnsServers,
                peerHandshakeConfirmed = linuxSession?.peerHandshakeConfirmed ?: false,
                onExit = linuxSession?.onExit,
                routedSocksAllowed = if (linux) {
                    shouldEnableLinuxWarpSocks(resolved.routePlan)
                } else {
                    shouldEnableWindowsWarpSocks(resolved.routePlan)
                },
                // An egress-only adapter intentionally owns no system routes.
                // Its scoped full relay must use the peer's actually admitted
                // full address families, not the empty system-route list.
                routedSocksIpv4Only = !hasFullWarpSocksIpv6Capability(resolved, linux, ipv6Enabled),
            )
        } catch (failure: Throwable) {
            StartupOutcome.Failed(
                failure = failure,
                pendingCleanup = linuxProvider?.takePendingCleanupSession(),
            )
        }
    }

    private fun reportWindowsStartupStage(stage: String) {
        runCatching { windowsStartupStageReporter(stage) }
    }

    fun disconnect() {
        synchronized(lock) {
            val alreadyStopped = !hasSessionResources() && state == State.STOPPED
            if (closed || operation != null || alreadyStopped) return
            beginDisconnect()
            executor.execute { stopSession() }
        }
    }

    /** Atomically refuse takeover cleanup for an ended or replaced full-tunnel session. */
    internal fun disconnectActiveNetworkGeneration(expectedGeneration: Long, stillCurrent: () -> Boolean): Boolean =
        synchronized(lock) {
            if (closed || operation != null || !state.isActive()) return@synchronized false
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
                throw IllegalStateException("Could not clean up the WARP egress lease.", diagnosticFailure)
            }
        }
    }

    private fun beginDisconnect() {
        operation = Operation.DISCONNECT
        state = State.STOPPING
        errorMessage = null
        diagnosticFailure = null
        publishSnapshot()
    }

    fun stopAndClose(): Boolean {
        var cancellation: AtomicBoolean? = null
        val stopTask = synchronized(lock) {
            closeTask?.let { return@synchronized it }
            if (closed) return true
            closed = true
            if (operation == Operation.CONNECT && state == State.STARTING && !connectPublicationStarted) {
                cancellation = cancelConnectRequested?.also { it.set(true) }
            }
            if (operation == null &&
                state == State.STOPPED &&
                !hasSessionResources()
            ) {
                clearTrafficSample()
                peerHandshakeConfirmed = false
                activeProfileName = null
                return@synchronized null
            }
            executor.submit<Boolean> {
                synchronized(lock) { beginDisconnect() }
                try {
                    awaitExitCleanup()
                    closePendingRoutedSocksStartup()
                    routedSocksServer?.close()
                    val current = session
                    if (current != null) current.close()
                    synchronized(lock) {
                        session = null
                        routedSocksServer = null
                        routedSocksAllowed = false
                    }
                    clearTrafficSample()
                    peerHandshakeConfirmed = false
                    activeEgressTarget = null
                    activeProfileName = null
                    state = State.STOPPED
                    errorMessage = null
                    true
                } catch (failure: Throwable) {
                    state = State.FAILED
                    errorMessage = safeStopError()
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
        cancellation?.let(cancelLinuxStart)
        if (stopTask == null) {
            executor.shutdown()
            trafficExecutor.shutdownNow()
            runCatching { executor.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS) }
            return true
        }
        var completed = false
        val stopped = try {
            stopTask.get(STOP_TIMEOUT_SECONDS, TimeUnit.SECONDS).also { completed = true }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("WARP", "Stop WARP connection", failure)
            false
        }
        if (stopped) {
            executor.shutdown()
            trafficExecutor.shutdownNow()
            runCatching { executor.awaitTermination(STOP_WAIT_SECONDS, TimeUnit.SECONDS) }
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

    private fun stopSession() {
        try {
            awaitExitCleanup()
            closePendingRoutedSocksStartup()
            routedSocksServer?.close()
            val current = session
            if (current != null) current.close()
            synchronized(lock) {
                session = null
                routedSocksServer = null
                routedSocksAllowed = false
            }
            clearTrafficSample()
            peerHandshakeConfirmed = false
            activeEgressTarget = null
            activeProfileName = null
            state = State.STOPPED
            errorMessage = null
        } catch (failure: Throwable) {
            state = State.FAILED
            errorMessage = safeStopError()
            diagnosticFailure = failure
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
            if (generation != generationAtStart || !state.isActive()) return
            state = State.FAILED
            routedSocksAllowed = false
            exitCleanup = cleanup
            routedSocksServer
        }
        val cleanupFailed = runCatching {
            closePendingRoutedSocksStartup()
            server?.close()
        }.isFailure
        synchronized(lock) {
            if (!cleanupFailed && routedSocksServer === server) routedSocksServer = null
            exitCleanup = null
            cleanup.complete(Unit)
            if (generation != generationAtStart || state == State.STOPPING || state == State.STOPPED) return
            clearTrafficSample()
            peerHandshakeConfirmed = false
            activeEgressTarget = null
            routedSocksServer = if (cleanupFailed) server else null
            state = State.FAILED
            errorMessage = if (session is WindowsNetworkBrokerClient.WindowsWarpBrokerSession) {
                "Потеряна связь со службой WARP в Windows. Трафик может идти без VPN. " +
                    "Нажмите «Отключить» и подключитесь заново."
            } else if (failure == null && exitCode == 0) {
                "The Linux WARP helper stopped unexpectedly. Routes remain fail-closed until Disconnect succeeds."
            } else {
                "The Linux WARP runtime exited unexpectedly. Routes remain fail-closed until Disconnect succeeds."
            }
            diagnosticFailure = failure ?: IllegalStateException(errorMessage)
            if (cleanupFailed && session !is WindowsNetworkBrokerClient.WindowsWarpBrokerSession) {
                errorMessage =
                    "The WARP SOCKS relay could not be stopped. Routes remain fail-closed until cleanup succeeds."
            }
            publishSnapshot()
        }
    }

    private fun closePendingRoutedSocksStartup() {
        val pending = synchronized(lock) { pendingRoutedSocksStartup } ?: return
        pending.close()
        synchronized(lock) {
            if (pendingRoutedSocksStartup === pending) pendingRoutedSocksStartup = null
        }
    }

    private fun awaitExitCleanup() {
        val cleanup = synchronized(lock) { exitCleanup }
        cleanup?.join()
    }

    private fun State.isActive(): Boolean = this == State.ACTIVE_UNVERIFIED || this == State.VERIFIED

    private fun currentPlatform(): HostPlatform {
        val osName = System.getProperty("os.name").orEmpty()
        val architecture = System.getProperty("os.arch").lowercase()
        if (architecture !in setOf("amd64", "x86_64", "x64")) return HostPlatform.UNSUPPORTED
        return when {
            osName.startsWith("Linux", ignoreCase = true) -> HostPlatform.LINUX
            osName.startsWith("Windows", ignoreCase = true) -> HostPlatform.WINDOWS
            else -> HostPlatform.UNSUPPORTED
        }
    }

    private fun safeError(): String = when (currentPlatform()) {
        HostPlatform.LINUX ->
            "Подключение WARP не удалось. Проверьте nftables или работу службы systemd-resolved, " +
                "установку helper/runtime и права pkexec."
        HostPlatform.WINDOWS ->
            "Подключение WARP не удалось. Проверьте установленную системную VPN-службу Windows и профиль."
        HostPlatform.UNSUPPORTED -> "WARP доступен только на Linux x64 и Windows x64."
    }

    private fun safeError(failure: Throwable): String {
        linuxHelperInstallHint(failure)?.let { return it }
        val errorCode = linuxHelperFailureDetails(failure)?.errorCode
        if (errorCode != null) return DesktopConnectionDiagnostics.sanitizeFailure(failure, safeError())
        return when {
            failure.causesContain("A conflicting VPN route policy is active") ||
                failure.causesContain("An earlier routing policy rule can bypass the Ozero tunnel") ->
                "Обнаружено правило маршрутизации другого VPN. " +
                    "Отключите другой VPN и повторите подключение; Ozero не менял чужие маршруты."
            currentPlatform() == HostPlatform.LINUX &&
                failure.causesContain("peer did not complete a handshake") ->
                "WARP peer не ответил на handshake за отведённое время. Проверьте профиль и сетевую доступность endpoint."
            else -> safeError()
        }
    }

    private fun Throwable.causesContain(message: String): Boolean {
        val visited = mutableSetOf<Throwable>()
        var current: Throwable? = this
        while (current != null && visited.add(current)) {
            if (current.message?.contains(message, ignoreCase = true) == true) return true
            current = current.cause
        }
        return false
    }

    private fun safeStopError(): String = when (currentPlatform()) {
        HostPlatform.LINUX -> "Не удалось полностью очистить WARP tunnel/route lease. Нажмите «Отключить» повторно."
        HostPlatform.WINDOWS ->
            "Не удалось полностью очистить WARP runtime и сетевые правила Windows. Повторите отключение."
        HostPlatform.UNSUPPORTED -> "Не удалось завершить очистку WARP runtime. Повторите отключение."
    }

    private fun startTrafficSampling(interfaceName: String) {
        synchronized(lock) {
            trafficTask?.cancel(true)
            trafficSample = null
            val samplingGeneration = generation
            trafficTask = trafficExecutor.scheduleAtFixedRate(
                {
                    val sample = trafficSampler.sample(interfaceName)
                    if (sample != null) {
                        synchronized(lock) {
                            val samplingSessionIsActive =
                                generation == samplingGeneration && state.isActive() && operation == null
                            if (samplingSessionIsActive && sample != trafficSample) {
                                trafficSample = sample
                                publishSnapshot()
                            }
                        }
                    }
                },
                0,
                TRAFFIC_SAMPLE_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun clearTrafficSample() {
        synchronized(lock) {
            trafficTask?.cancel(true)
            trafficTask = null
            trafficSample = null
        }
    }

    private enum class HostPlatform { LINUX, WINDOWS, UNSUPPORTED }

    private companion object {
        const val STOP_WAIT_SECONDS = 5L
        private const val STOP_TIMEOUT_SECONDS = 20L
        const val TRAFFIC_SAMPLE_INTERVAL_SECONDS = 1L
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
