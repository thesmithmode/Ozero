package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import ru.ozero.desktop.LAN_BYPASS_CONFLICT
import ru.ozero.desktop.desktopIdentityBoundPolicySupported
import ru.ozero.desktop.invalidLinuxPolicyLanBypass
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRuleSetPreparation
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.shared.routingui.RoutingConfig

/** Owns the policy classifier, all selected engine targets, and their shared route lease. */
internal class DesktopPolicyRuntime(
    internal val policyStore: DesktopRoutingPolicyStore,
    internal val ruleSetFiles: RoutingRuleSetFiles,
    private val cancelPendingStarts: (Set<String>) -> Unit = {
        LinuxHelperSessionBroker.cancelPendingStartsAsync(it)
    },
    internal val resetRouteEvents: () -> Unit = { ru.ozero.enginescore.RouteLogs.buffer.reset() },
    internal val runnerFactory: () -> SingboxPolicyTunRunner = SingboxPolicyTunRunner::extractBundled,
) : AutoCloseable {
    constructor(
        policyStore: DesktopRoutingPolicyStore,
        cancelPendingStarts: (Set<String>) -> Unit = { LinuxHelperSessionBroker.cancelPendingStartsAsync(it) },
        resetRouteEvents: () -> Unit = { ru.ozero.enginescore.RouteLogs.buffer.reset() },
        runnerFactory: () -> SingboxPolicyTunRunner = SingboxPolicyTunRunner::extractBundled,
    ) : this(
        policyStore, DesktopRuleSetStore(DesktopPaths.current.ruleSets()), cancelPendingStarts, resetRouteEvents,
        runnerFactory,
    )

    internal val lock = Any()
    internal val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-policy-runtime").apply { isDaemon = true }
    }
    internal var runner: SingboxPolicyTunRunner? = null
    internal val autoProtection = PolicyAutoProtection()
    internal var pendingTargets: List<PolicyTargetCleanup> = emptyList()
    internal var startingTargetIds: List<String> = emptyList()
    internal var engineId: String? = null
    internal var liveEngineIds: List<String> = emptyList()
    internal var activeProxyEndpoint: SocksEndpoint? = null
    internal var verified = false
    internal var policySession: PolicySession? = null
    private var proofGeneration = 0L

    /** Identity changes on every start, including a reconnect to the same engine. */
    internal class PolicySession(
        val policy: DesktopRoutingPolicy,
        val engineId: String,
        val dnsServerAddress: String,
        internal val proof: PolicyRevisionProof = PolicyRevisionProof(emptyList(), true),
        val ipv4Only: Boolean = false,
        internal val windowsLeaseVerifier: (() -> String)? = null,
    ) {
        data class Evidence(val generation: Long, val result: LinuxPolicyProbeResult?)

        @Volatile
        internal var evidence = Evidence(0, null)

        val probeResult: LinuxPolicyProbeResult? get() = evidence.result

        internal var probe: Job? = null
        internal var everVerified = false
        internal val networkProof = PolicyNetworkProof()
        internal val autoWatch = PolicyAutoWatch()

        @Volatile internal var networkRecovery = PolicyNetworkRecovery.NONE
        internal var probeNetworkGeneration = 0L
        internal var probeNetworkClaimed = false
    }

    private var autoLossOwner: PolicySession? = null
    internal var operationPending = false
    internal var startupCommitted = false
    internal var disconnecting = false
    private val operations = PolicyRuntimeOperations(lock)
    private val shutdown = PolicyRuntimeShutdown(lock, executor, operations, ::cancelConnect, ::disconnect)
    internal val isClosedForProbe: Boolean get() = shutdown.closed
    internal var errorMessage: String? = null
    internal val diagnostics = PolicyRuntimeDiagnostics(lock)
    private val classifierRecovery = PolicyClassifierRecovery(lock, executor, diagnostics::record)

    @Volatile internal var cancelStartRequested = false

    @Volatile internal var startupThread: Thread? = null

    fun snapshot(): DesktopProxyConnection.Snapshot = synchronized(lock) {
        policyRuntimeSnapshot(
            runner, pendingTargets, startingTargetIds, engineId, liveEngineIds, activeProxyEndpoint,
            verified, proofGeneration, operationPending, disconnecting, errorMessage, diagnostics, autoProtection.held,
        )
    }

    val currentPolicySession: PolicySession? get() = synchronized(lock) { policySession }

    fun confirmedAutoLoss(expected: PolicySession): AutoPolicyLoss? = synchronized(lock) {
        val busy = operationPending || disconnecting || classifierRecovery.inFlight
        val unavailable = policySession !== expected || !autoProtection.held || shutdown.closed
        if (unavailable || busy || expected.probe?.isActive == true) {
            return@synchronized null
        }
        runner?.let { expected.confirmedLoss(it) }
    }

    val ownsVerifiedEvidence: EvidenceCheck = { session, expected, result ->
        synchronized(lock) {
            val sameOwner = policySession === session && policyEvidenceMatches(session, expected, result, engineId)
            val ready = verified && !operationPending && !disconnecting && !shutdown.closed
            val active = runner?.state() == SingboxPolicyTunRunner.State.Active
            sameOwner && ready && active
        }
    }

    /** A local network change invalidates traffic evidence without stopping the route lease. */
    fun networkChanged(): Unit = synchronized(lock) {
        val session = policySession ?: return@synchronized
        // Network/wake events invalidate stability even when the classifier is
        // already Failed. No wall-clock gap can rearm an exhausted budget.
        classifierRecovery.invalidateHealth()
        val inactive = runner?.state() != SingboxPolicyTunRunner.State.Active
        if (shutdown.closed || disconnecting || inactive) return@synchronized
        session.networkProof.changed(PolicyTime.now())
        session.autoWatch.invalidate()
        session.networkRecovery = PolicyNetworkRecovery.RECOVERING
        val evidence = if (verified) {
            LinuxPolicyProbeResult.Unavailable("Соединение требует повторной проверки.")
        } else {
            session.probeResult
        }
        verified = false
        session.evidence = PolicySession.Evidence(++proofGeneration, evidence)
    }

    /** Check for stale evidence and optionally claim the next bounded probe. */
    fun recheck(
        session: PolicySession, job: Job? = null, periodicAuto: Boolean = false, now: PolicyTime = PolicyTime.now(),
    ): Boolean {
        val revisions = session.proof.revisions()
        return synchronized(lock) {
            if (policySession !== session) return@synchronized false
            val currentRunner = runner
            val recoveryAllowed = !operationPending && !disconnecting && !shutdown.closed
            val proofIsCurrent = session.hasCurrentProof(verified, revisions)
            classifierRecovery.observeHealthy(
                recoveryAllowed && proofIsCurrent && currentRunner?.state() == SingboxPolicyTunRunner.State.Active
            )
            if (scheduleClassifierRecovery(session, currentRunner, recoveryAllowed, job == null)) {
                return@synchronized false
            }
            verified = session.invalidateStaleProof(verified, revisions) { ++proofGeneration }
            val periodicDue = session.periodicAutoDue(periodicAuto, autoProtection.held, verified, revisions, now)
            if (!recheckAllowed(verified, periodicDue, operationPending, disconnecting, shutdown.closed, runner)) {
                return@synchronized false
            }
            if (periodicDue && job == null) return@synchronized true
            if (periodicDue) {
                session.startPeriodicAuto(now)
                verified = false
            }
            val claimed = session.claimRecheck(revisions, job, now)
            val recovery = session.networkProof.recovery(now)
            if (session.networkRecovery != recovery) {
                session.networkRecovery = recovery
                session.evidence = PolicySession.Evidence(++proofGeneration, session.probeResult)
            }
            claimed
        }
    }

    private fun scheduleClassifierRecovery(
        session: PolicySession,
        currentRunner: SingboxPolicyTunRunner?,
        recoveryAllowed: Boolean,
        allowSchedule: Boolean,
    ): Boolean = classifierRecovery.scheduleIfFailed(
        session, currentRunner, recoveryAllowed, allowSchedule,
        stillCurrent = {
            val sameOwner = policySession === session && runner === currentRunner
            sameOwner && !disconnecting && !shutdown.closed
        },
        onPending = {
            verified = false
            session.evidence = PolicySession.Evidence(
                ++proofGeneration,
                LinuxPolicyProbeResult.Unavailable("Восстанавливаем соединение; защита маршрутов сохранена."),
            )
        },
        onRecovered = {
            verified = false
            errorMessage = null
            session.networkProof.changed(PolicyTime.now())
            session.autoWatch.invalidate()
            session.networkRecovery = PolicyNetworkRecovery.RECOVERING
            session.evidence = PolicySession.Evidence(
                ++proofGeneration,
                LinuxPolicyProbeResult.Unavailable("Соединение требует повторной проверки."),
            )
        },
    )

    fun completeRecheck(
        session: PolicySession, job: Job, result: LinuxPolicyProbeResult, now: PolicyTime = PolicyTime.now(),
    ): Boolean {
        val revisions = session.proof.revisions()
        return synchronized(lock) {
            if (policySession !== session || session.probe !== job || job.isCancelled) return@synchronized false
            if (shutdown.closed || operationPending || disconnecting) return@synchronized false
            if (runner?.state() != SingboxPolicyTunRunner.State.Active) return@synchronized false
            if (!session.proof.matches(revisions)) return@synchronized false
            if (!session.networkProof.current(session.probeNetworkGeneration, now, session.probeNetworkClaimed)) {
                return@synchronized false
            }
            verified = session.completeProof(result, now) { ++proofGeneration }
            classifierRecovery.recordProofValidity(verified)
            true
        }
    }

    fun markVerified(
        expected: PolicySession? = null,
        result: LinuxPolicyProbeResult? = null,
        now: PolicyTime = PolicyTime.now(),
    ): Boolean {
        val revisions = expected?.proof?.revisions().orEmpty()
        return synchronized(lock) {
            if (!startupSessionMatches(policySession, expected)) return@synchronized false
            if (result is LinuxPolicyProbeResult.Failed) return@synchronized false
            if (shutdown.closed || operationPending || disconnecting) return@synchronized false
            if (runner?.state() != SingboxPolicyTunRunner.State.Active) return@synchronized false
            if (expected != null) {
                verified = expected.confirmStartupProof(result, revisions, now) { ++proofGeneration }
            } else {
                verified = true
            }
            classifierRecovery.recordProofValidity(
                verified && expected != null && result is LinuxPolicyProbeResult.Verified
            )
            true
        }
    }

    fun connectWithOutcome(
        engine: DesktopProxyEngine,
        configJson: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean,
        routingEngineId: String = engine.id,
        additionalTargetFactories: List<PolicyTunTargetFactory> = emptyList(),
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        dnsServerAddress: String = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
        autoStart: ProtectedAutoStart? = null,
        onCancelledCleanup: () -> Unit = {},
    ): CompletableFuture<DesktopProxyConnection.StartOutcome> = connectPolicyWithOutcome(
        engine, configJson, upstreamHosts, routingEngineId, additionalTargetFactories,
    ) { targets, factories ->
        startTargets(
            targets, bypassLan, factories, routingEngineId, consentHandover,
            ipv6Enabled, dnsServerAddress, handoverIdentity, autoStart, onCancelledCleanup,
        )
    }

    fun startTargets(
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean,
        targetFactories: List<PolicyTunTargetFactory> = emptyList(),
        activeEngineId: String? = null,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        dnsServerAddress: String = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
        handoverIdentity: LinuxRouteHandoverIdentity? = null,
        autoStart: ProtectedAutoStart? = null,
        onCancelledCleanup: () -> Unit = {},
    ): CompletableFuture<DesktopProxyConnection.StartOutcome> {
        val outcome = CompletableFuture<DesktopProxyConnection.StartOutcome>()
        val reservedEngineId = activeEngineId
            ?: targets.firstOrNull()?.engineId
            ?: targetFactories.firstOrNull()?.engineId
        synchronized(lock) {
            val busy = shutdown.closed || operationPending || runner != null || pendingTargets.isNotEmpty()
            val noTargets = targets.isEmpty() && targetFactories.isEmpty()
            if (busy || noTargets || !autoProtection.admit(autoStart)) {
                outcome.complete(DesktopProxyConnection.StartOutcome.Rejected)
                return outcome
            }
            autoLossOwner = null
            operationPending = true
            operations.track(outcome)
            startupCommitted = false
            disconnecting = false
            engineId = checkNotNull(reservedEngineId)
            startingTargetIds = targets.map(PolicyTunTarget::engineId) +
                targetFactories.map(PolicyTunTargetFactory::engineId)
            classifierRecovery.reset()
            liveEngineIds = emptyList()
            activeProxyEndpoint = null
            verified = false
            errorMessage = null
            diagnostics.clear()
            cancelStartRequested = false
        }
        PolicyRuntimeStartup(
            this, targets, targetFactories, bypassLan, reservedEngineId, consentHandover,
            ipv6Enabled, dnsServerAddress, handoverIdentity, autoStart, outcome,
        ).execute()
        // A coroutine cancelling its await must not complete the operation tracked for shutdown.
        return outcome.thenApply { result ->
            // Cancellation is reported only after releasing both runner and targets.
            if (result == DesktopProxyConnection.StartOutcome.Cancelled) onCancelledCleanup()
            result
        }
    }

    fun cancelConnect(): Boolean = synchronized(lock) {
        policySession?.probe?.takeUnless { it.isCompleted || it.isCancelled }?.let {
            it.cancel()
            return@synchronized true
        }
        if (!operationPending || disconnecting || startupCommitted) return@synchronized false
        cancelStartRequested = true
        startupThread?.interrupt()
        cancelPendingStarts(setOf("singbox-tun", "singbox-run", "routes"))
        true
    }

    fun disconnect(): CompletableFuture<Boolean> = disconnectSession(null)

    fun disconnectSession(expected: PolicySession?): CompletableFuture<Boolean> =
        checkNotNull(beginDisconnect(expected, null))

    fun disconnectForAutoLoss(expected: PolicySession, cancelled: Boolean = false): CompletableFuture<Boolean> =
        if (cancelled) {
            checkNotNull(beginDisconnect(null, null, cancelledTransfer = expected))
        } else {
            checkNotNull(beginDisconnect(expected, null, transfer = true))
        }

    /** Claims this exact session before marking its leases for takeover. The callback must not perform IO. */
    fun disconnectSessionForTakeover(
        expected: PolicySession,
        prepare: () -> Boolean,
    ): CompletableFuture<Boolean>? = beginDisconnect(expected, null, prepare)

    // A settings screen can still show the previous monitor tick. Decide ownership and claim
    // cleanup under the same lock. Only a non-owner should disconnect its standalone engine.
    fun disconnectIfOwnedBy(owner: String): CompletableFuture<Boolean>? = beginDisconnect(null, owner)

    private fun beginDisconnect(
        expected: PolicySession?,
        owner: String?,
        prepareTakeover: (() -> Boolean)? = null,
        transfer: Boolean = false,
        cancelledTransfer: PolicySession? = null,
    ): CompletableFuture<Boolean>? {
        val result = CompletableFuture<Boolean>()
        val pendingProbe: Job?
        val cancelRecovery: Boolean
        val retainGuard: Boolean
        synchronized(lock) {
            if (owner != null && engineId != owner) return null
            if (cancelledTransfer != null && autoLossOwner !== cancelledTransfer) {
                return CompletableFuture.completedFuture(true)
            }
            if (operationPending || (expected != null && expected !== policySession)) {
                return if (prepareTakeover != null) null else CompletableFuture.completedFuture(false)
            }
            if (!autoLossTransferAllowed(transfer, expected, ::confirmedAutoLoss)) {
                return CompletableFuture.completedFuture(false)
            }
            retainGuard = retainPolicyGuard(transfer, expected, prepareTakeover, autoProtection)
            if (hasNoPolicyResources(runner, pendingTargets, autoProtection)) {
                return completeEmptyDisconnect(owner, prepareTakeover, result)
            }
            if (!takeoverPrepared(prepareTakeover, runner)) return null
            autoLossOwner = if (transfer) expected else null
            pendingProbe = policySession?.probe
            cancelRecovery = classifierRecovery.inFlight
            policySession = null
            operationPending = true
            operations.track(result)
            disconnecting = true
            verified = false
            errorMessage = null
        }
        // Stop is explicit authorization to cancel the retained classifier retry.
        // The executor still serializes final cleanup behind the retry worker.
        if (cancelRecovery) runCatching { cancelPendingStarts(setOf("singbox-run")) }.onFailure(diagnostics::record)
        scheduleDisconnectAfterProbe(this, pendingProbe, result, expected.takeIf { transfer }, retainGuard)
        // Timed-out callers can abandon this view while cleanup continues to own the leases.
        return result.copy()
    }

    // Called while holding lock: an empty failed attempt retains diagnostics, not ownership.
    private fun completeEmptyDisconnect(
        owner: String?,
        prepareTakeover: (() -> Boolean)?,
        result: CompletableFuture<Boolean>,
    ): CompletableFuture<Boolean>? {
        if (owner != null || prepareTakeover != null) return null
        engineId = null
        liveEngineIds = emptyList()
        activeProxyEndpoint = null
        errorMessage = null
        result.complete(true)
        return result
    }

    fun stopAndClose(timeoutSeconds: Long = 20): Boolean = shutdown.stopAndClose(timeoutSeconds)

    override fun close() {
        stopAndClose()
    }
}

private fun DesktopPolicyRuntime.PolicySession.hasCurrentProof(verified: Boolean, revisions: List<String?>): Boolean =
    verified && probeResult is LinuxPolicyProbeResult.Verified && proof.matches(revisions)

private fun recheckAllowed(
    verified: Boolean, periodicDue: Boolean, operationPending: Boolean, disconnecting: Boolean,
    closed: Boolean, runner: SingboxPolicyTunRunner?,
): Boolean = !(verified && !periodicDue || operationPending || disconnecting || closed) &&
    runner?.state() == SingboxPolicyTunRunner.State.Active

private fun retainPolicyGuard(
    transfer: Boolean, expected: DesktopPolicyRuntime.PolicySession?, prepareTakeover: (() -> Boolean)?,
    protection: PolicyAutoProtection,
): Boolean = transfer || (expected != null && prepareTakeover == null && protection.continuing)

private fun hasNoPolicyResources(
    runner: SingboxPolicyTunRunner?, targets: List<PolicyTargetCleanup>, protection: PolicyAutoProtection,
): Boolean = runner == null && targets.isEmpty() && !protection.held

private fun scheduleDisconnectAfterProbe(
    runtime: DesktopPolicyRuntime,
    probe: Job?,
    result: CompletableFuture<Boolean>,
    transferFrom: DesktopPolicyRuntime.PolicySession?,
    retainGuard: Boolean,
) {
    val schedule = { PolicyRuntimeDisconnect(runtime, result, transferFrom, retainGuard).schedule() }
    // Keep protected routes until the bound probe has stopped using them.
    if (probe != null && !probe.isCompleted) {
        probe.cancel()
        probe.invokeOnCompletion { schedule() }
    } else {
        schedule()
    }
}

internal fun prepareStartupRouting(
    liveTargets: List<PolicyTunTarget>,
    targetFactories: List<PolicyTunTargetFactory>,
    consentHandover: Boolean,
    handoverIdentity: LinuxRouteHandoverIdentity?,
    policyStore: DesktopRoutingPolicyStore,
    bypassLan: Boolean,
    ruleSetFiles: RoutingRuleSetFiles,
    autoStart: ProtectedAutoStart?,
    prepareGuard: (ProtectedAutoStart) -> Unit,
) = run {
    val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    val planned = (
        liveTargets.map(PolicyTunTarget::engineId) +
            targetFactories.map(PolicyTunTargetFactory::engineId)
        ).toSet()
    require(!consentHandover || handoverIdentity == null || desktopIdentityBoundPolicySupported(linux, planned)) {
        "The routing policy requires manual VPN handover before native targets start."
    }
    val snapshot = loadCompatibleRoutingSnapshot(policyStore, bypassLan, ruleSetFiles)
    if (autoStart != null) {
        require(!consentHandover && handoverIdentity == null && planned.size == 1)
        prepareGuard(autoStart)
    }
    snapshot
}

private fun takeoverPrepared(prepare: (() -> Boolean)?, runner: SingboxPolicyTunRunner?): Boolean {
    if (prepare == null) return true
    if (runner?.state() != SingboxPolicyTunRunner.State.Active) return false
    return runCatching(prepare).getOrDefault(false)
}

private fun startupSessionMatches(
    session: DesktopPolicyRuntime.PolicySession?, expected: DesktopPolicyRuntime.PolicySession?,
): Boolean {
    if (expected != null) return session === expected
    return session != null && !session.proof.hasReaders() && session.networkProof.generation == 0L
}

private fun policyEvidenceMatches(
    session: DesktopPolicyRuntime.PolicySession?,
    expected: String?,
    result: LinuxPolicyProbeResult?,
    engineId: String?,
): Boolean {
    if (session == null || result !is LinuxPolicyProbeResult.Verified) return false
    return session.engineId == expected && engineId == expected && session.probeResult === result
}

private fun autoLossTransferAllowed(
    transfer: Boolean,
    expected: DesktopPolicyRuntime.PolicySession?,
    confirmedLoss: (DesktopPolicyRuntime.PolicySession) -> AutoPolicyLoss?,
): Boolean = !transfer || (expected != null && confirmedLoss(expected) != null)

internal typealias EvidenceCheck = (DesktopPolicyRuntime.PolicySession?, String?, LinuxPolicyProbeResult?) -> Boolean

private typealias PolicyStartOutcome = CompletableFuture<DesktopProxyConnection.StartOutcome>

private fun connectPolicyWithOutcome(
    engine: DesktopProxyEngine,
    configJson: String,
    upstreamHosts: List<String>,
    routingEngineId: String,
    additionalTargetFactories: List<PolicyTunTargetFactory>,
    start: (List<PolicyTunTarget>, List<PolicyTunTargetFactory>) -> PolicyStartOutcome,
): CompletableFuture<DesktopProxyConnection.StartOutcome> {
    val primaryOwner = UnstartedPolicyProxyOwner(engine as? AutoCloseable)
    val proxy = PolicyTunTargetFactory(routingEngineId, primaryOwner) {
        primaryOwner.transfer()
        PolicyTunTargetProxy.startOwned(engine, configJson, upstreamHosts, routingEngineId)
    }
    return start(emptyList(), listOf(proxy) + additionalTargetFactories)
}

private fun policyRuntimeSnapshot(
    runner: SingboxPolicyTunRunner?,
    pendingTargets: List<PolicyTargetCleanup>,
    startingTargetIds: List<String>,
    engineId: String?,
    liveEngineIds: List<String>,
    activeProxyEndpoint: SocksEndpoint?,
    verified: Boolean,
    proofGeneration: Long,
    operationPending: Boolean,
    disconnecting: Boolean,
    errorMessage: String?,
    diagnostics: PolicyRuntimeDiagnostics,
    guardHeld: Boolean,
): DesktopProxyConnection.Snapshot {
    val state = runner?.state()
    val vpnState = when {
        operationPending && !disconnecting -> DesktopVpnController.State.STARTING
        disconnecting -> DesktopVpnController.State.STOPPING
        state == SingboxPolicyTunRunner.State.Active && verified -> DesktopVpnController.State.VERIFIED
        state == SingboxPolicyTunRunner.State.Active -> DesktopVpnController.State.ACTIVE_UNVERIFIED
        state == SingboxPolicyTunRunner.State.Starting -> DesktopVpnController.State.STARTING
        state == SingboxPolicyTunRunner.State.Stopping -> DesktopVpnController.State.STOPPING
        state is SingboxPolicyTunRunner.State.Failed -> DesktopVpnController.State.FAILED
        pendingTargets.isNotEmpty() || guardHeld -> DesktopVpnController.State.FAILED
        else -> DesktopVpnController.State.STOPPED
    }
    val owner = engineId.takeIf { operationPending || runner != null || pendingTargets.isNotEmpty() || guardHeld }
    return DesktopProxyConnection.Snapshot(
        state = vpnState,
        operationPending = operationPending,
        disconnecting = disconnecting,
        engineId = owner,
        diagnosticEngineId = engineId.takeIf { owner == null },
        errorMessage = errorMessage?.let {
            DesktopConnectionDiagnostics.sanitizeMessage(it, "The desktop routing policy failed.")
        } ?: (state as? SingboxPolicyTunRunner.State.Failed)?.message?.let {
            DesktopConnectionDiagnostics.sanitizeMessage(it, "The desktop routing policy failed.")
        },
        liveEngineIds = liveEngineIds.takeIf { state == SingboxPolicyTunRunner.State.Active }.orEmpty(),
        diagnosticFailure = diagnostics.failure,
        activeProxyEndpoint = activeProxyEndpoint.takeIf {
            vpnState.isActive()
        },
        policyProofGeneration = proofGeneration,
        reservedEngineIds = (
            startingTargetIds + runner?.retainedTargetIds.orEmpty() +
                pendingTargets.map(PolicyTargetCleanup::engineId)
            ).distinct(),
    )
}

/** Coordinates final shutdown without taking ownership of the runtime's routes or targets. */
private class PolicyRuntimeShutdown(
    private val lock: Any,
    private val executor: java.util.concurrent.ExecutorService,
    private val operations: PolicyRuntimeOperations,
    private val cancelConnect: () -> Boolean,
    private val disconnect: () -> CompletableFuture<Boolean>,
) {
    private val closeLock = Any()
    var closed = false
        private set

    fun stopAndClose(timeoutSeconds: Long): Boolean = synchronized(closeLock) {
        val alreadyClosed = synchronized(lock) {
            if (closed) {
                true
            } else {
                closed = true
                false
            }
        }
        if (alreadyClosed) return@synchronized true
        val stopped = try {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            val pending = operations.current()
            if (pending != null && !pending.isDone) {
                cancelConnect()
                pending.get((deadline - System.nanoTime()).coerceAtLeast(0), TimeUnit.NANOSECONDS)
            }
            val remaining = (deadline - System.nanoTime()).coerceAtLeast(0)
            disconnect().get(remaining, TimeUnit.NANOSECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Routing", "Stop routing policy", failure)
            false
        }
        if (stopped) {
            executor.shutdown()
        } else {
            synchronized(lock) { closed = false }
        }
        stopped
    }
}

/** A bounded retry budget for one owned connection, not a second Auto connection. */
private class PolicyClassifierRecovery(
    private val lock: Any,
    private val executor: Executor,
    private val onFailure: (Throwable) -> Unit,
) {
    private val budget = PolicyClassifierRecoveryBudget()
    val inFlight: Boolean get() = budget.inFlight

    fun observeHealthy(healthy: Boolean) = budget.observeHealthy(System.nanoTime(), healthy)

    fun invalidateHealth() = budget.invalidateHealth()

    fun recordProofValidity(valid: Boolean) {
        if (!valid) invalidateHealth()
    }

    /** Admitted by the runtime lock. Previous proof must stop before replacement. */
    fun scheduleIfFailed(
        session: DesktopPolicyRuntime.PolicySession,
        runner: SingboxPolicyTunRunner?,
        recoveryAllowed: Boolean,
        initiate: Boolean,
        stillCurrent: () -> Boolean,
        onPending: () -> Unit,
        onRecovered: () -> Unit,
    ): Boolean {
        if (!recoveryAllowed || runner?.canRecoverClassifier != true) return false
        if (!initiate || !budget.claim(PolicyTime.now())) return true
        val previousProbe = session.probe
        previousProbe?.cancel()
        onPending()
        executor.execute {
            runBlocking { previousProbe?.join() }
            val allowed = synchronized(lock, stillCurrent)
            val recovered = allowed &&
                runCatching {
                    runner.recoverClassifier() == SingboxPolicyTunRunner.State.Active
                }.onFailure(onFailure).getOrDefault(false)
            synchronized(lock) {
                budget.finish(PolicyTime.now())
                if (stillCurrent()) {
                    if (session.probe === previousProbe) session.probe = null
                    // Process readiness never restores verified traffic evidence.
                    if (recovered) onRecovered()
                }
            }
        }
        return true
    }

    fun reset() = budget.reset()
}

private class PolicyRuntimeOperations(private val lock: Any) {
    private var inFlight: CompletableFuture<*>? = null

    fun current(): CompletableFuture<*>? = synchronized(lock) { inFlight }

    fun track(operation: CompletableFuture<*>) = synchronized(lock) {
        inFlight = operation
        operation.whenComplete { _, _ ->
            synchronized(lock) {
                if (inFlight === operation) inFlight = null
            }
        }
        Unit
    }
}

internal class PolicyRuntimeDiagnostics(private val lock: Any) {
    var failure: Throwable? = null
        private set

    fun clear() = synchronized(lock) { failure = null }

    fun record(failure: Throwable?) = synchronized(lock) {
        if (failure == null) return@synchronized
        val primary = this.failure
        if (primary == null) {
            this.failure = failure
        } else {
            addSuppressedFailure(primary, failure)
        }
    }
}

private fun loadCompatibleRoutingSnapshot(
    store: DesktopRoutingPolicyStore,
    bypassLan: Boolean,
    ruleSetFiles: RoutingRuleSetFiles,
): DesktopRoutingPolicyStore.RoutingSnapshot = store.loadSnapshot().also {
    require(!invalidLinuxPolicyLanBypass(it.config, bypassLan)) { LAN_BYPASS_CONFLICT }
    (ruleSetFiles as? DesktopRuleSetPreparation)?.prepare(it.config)
}

internal fun checkRoutingUnchanged(
    policyStore: DesktopRoutingPolicyStore,
    result: SingboxPolicyTunRunner.State,
    routing: RoutingConfig,
) {
    if (result == SingboxPolicyTunRunner.State.Active) requireCurrentRouting(policyStore, routing)
}

internal fun requireCurrentRouting(policyStore: DesktopRoutingPolicyStore, routing: RoutingConfig) {
    check(policyStore.loadConfig() == routing) {
        "The routing policy changed during connection startup."
    }
}

internal fun preparePolicyTargets(
    factories: List<PolicyTunTargetFactory>,
    liveTargets: MutableList<PolicyTunTarget>,
    startupResources: MutableList<PolicyTargetCleanup>,
    activeEngineId: String?,
    beforeStart: () -> DesktopRoutingPolicyStore.RoutingSnapshot,
    isCancelled: () -> Boolean,
): DesktopRoutingPolicyStore.RoutingSnapshot {
    // The marked ByeDPI helper must not precede native egress group admission.
    val linux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    val ordered = if (linux) {
        factories.sortedBy {
            if (it.engineId in
                setOf("byedpi", "byedpi-singbox")
            ) {
                1
            } else {
                0
            }
        }
    } else {
        factories
    }
    val stored = createTargets(ordered, liveTargets, startupResources, beforeStart, isCancelled)
    // Preparation order may differ from active routing order when the active
    // SOCKS target depends on an already admitted native egress group.
    if (ordered != factories) liveTargets.sortBy { if (it.engineId == activeEngineId) 0 else 1 }
    return stored
}

private fun createTargets(
    targetFactories: List<PolicyTunTargetFactory>,
    liveTargets: MutableList<PolicyTunTarget>,
    startupResources: MutableList<PolicyTargetCleanup>,
    beforeStart: () -> DesktopRoutingPolicyStore.RoutingSnapshot,
    isCancelled: () -> Boolean,
): DesktopRoutingPolicyStore.RoutingSnapshot {
    // Acquire all preallocated startup owners before cancellation or ordering can
    // skip a factory entirely (notably a primary marked ByeDPI started last).
    val registered = targetFactories.map { factory ->
        factory to factory.cleanupAfterFailedStart?.let { PolicyTargetCleanup(factory.engineId, it) }
    }
    startupResources.addAll(registered.mapNotNull { it.second })
    requirePolicyStartupNotCancelled(isCancelled)
    val stored = beforeStart()
    registered.forEach { (factory, failedStartCleanup) ->
        requirePolicyStartupNotCancelled(isCancelled)
        require(factory.engineId !in liveTargets.map(PolicyTunTarget::engineId)) {
            "A routing engine target was requested more than once."
        }
        // A claimed factory owner is now the newest acquisition. Preserve
        // reverse acquisition cleanup for already-created targets.
        failedStartCleanup?.let {
            startupResources.remove(it)
            startupResources.add(it)
        }
        val target = try {
            factory.create()
        } catch (pending: PolicyTargetStartupFailure) {
            startupResources += PolicyTargetCleanup(factory.engineId, pending.pendingCleanup)
            throw pending.primaryFailure
        }
        failedStartCleanup?.let(startupResources::remove)
        startupResources += PolicyTargetCleanup(target.engineId, target)
        liveTargets += target
        require(target.engineId == factory.engineId) {
            "A routing target factory returned a different engine identifier."
        }
    }
    requirePolicyStartupNotCancelled(isCancelled)
    return stored
}

private fun requirePolicyStartupNotCancelled(isCancelled: () -> Boolean) {
    if (isCancelled()) throw kotlinx.coroutines.CancellationException("Connection cancelled")
}

internal fun releaseRunner(runner: SingboxPolicyTunRunner, onFailure: (Throwable) -> Unit): Boolean {
    try {
        runner.close()
    } catch (failure: Throwable) {
        onFailure(failure)
        return false
    }
    val state = runner.state()
    (state as? SingboxPolicyTunRunner.State.Failed)?.failure?.let(onFailure)
    return state == SingboxPolicyTunRunner.State.Stopped && !runner.hasPendingCleanup()
}

internal data class PolicyTargetCleanup(val engineId: String, val resource: AutoCloseable) :
    AutoCloseable by resource

internal fun closeUnownedTargets(
    targets: List<PolicyTargetCleanup>,
    onFailure: (Throwable) -> Unit,
): List<PolicyTargetCleanup> = targets.asReversed().filter { target ->
    runCatching { target.close() }.onFailure(onFailure).isFailure
}.asReversed()

private fun DesktopVpnController.State.isActive(): Boolean =
    this == DesktopVpnController.State.ACTIVE_UNVERIFIED || this == DesktopVpnController.State.VERIFIED

/** Connectivity-probe hosts used when the configured final action permits the override. */
internal val PROBE_HOSTS: List<String> =
    DesktopInternetVerifier.DEFAULT_ENDPOINTS.map { java.net.URI(it).host }.distinct()

internal fun policyStartupOutcome(
    result: SingboxPolicyTunRunner.State,
    snapshot: DesktopProxyConnection.Snapshot,
    cleanupComplete: Boolean,
): DesktopProxyConnection.StartOutcome = if (result == SingboxPolicyTunRunner.State.Active) {
    DesktopProxyConnection.StartOutcome.Started
} else {
    DesktopProxyConnection.StartOutcome.Failed(
        snapshot.errorMessage ?: "The desktop routing policy did not become active.",
        cleanupComplete = cleanupComplete,
        failure = snapshot.diagnosticFailure,
    )
}

internal fun policyProbeDnsAddress(target: DesktopPolicyTunOutboundTarget, defaultAddress: String): String =
    if (target.enterpriseDns) ENTERPRISE_DNS_ADDRESS else defaultAddress
