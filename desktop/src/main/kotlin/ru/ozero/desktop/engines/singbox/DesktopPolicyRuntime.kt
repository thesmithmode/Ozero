package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Job
import ru.ozero.desktop.settings.DesktopApplicationExceptionLogging
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.RoutingRuleSetFiles
import ru.ozero.desktop.settings.DesktopPaths
import ru.ozero.desktop.vpn.core.DesktopInternetVerifier
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker

/** Owns the policy classifier, all selected engine targets, and their shared route lease. */
internal class DesktopPolicyRuntime(
    private val policyStore: DesktopRoutingPolicyStore,
    private val ruleSetFiles: RoutingRuleSetFiles,
    private val runnerFactory: () -> SingboxPolicyTunRunner = SingboxPolicyTunRunner::extractBundled,
) : AutoCloseable {
    constructor(
        policyStore: DesktopRoutingPolicyStore,
        runnerFactory: () -> SingboxPolicyTunRunner = SingboxPolicyTunRunner::extractBundled,
    ) : this(policyStore, DesktopRuleSetStore(DesktopPaths.current.ruleSets()), runnerFactory)

    private fun legacyProbePolicy(): DesktopRoutingPolicy =
        runCatching { policyStore.load() }.getOrElse { DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()) }

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-policy-runtime").apply { isDaemon = true }
    }
    private var runner: SingboxPolicyTunRunner? = null
    private var pendingTargets: List<PolicyTunTarget> = emptyList()
    private var engineId: String? = null
    private var liveEngineIds: List<String> = emptyList()
    private var activeProxyEndpoint: SocksEndpoint? = null
    private var verified = false
    private var policySession: PolicySession? = null

    /** Identity changes on every start, including a reconnect to the same engine. */
    internal class PolicySession(
        val policy: DesktopRoutingPolicy,
        val engineId: String,
        val dnsServerAddress: String,
    ) {
        @Volatile
        var probeResult: LinuxPolicyProbeResult? = null
            internal set

        internal var probe: Job? = null
    }

    private var operationPending = false
    private var disconnecting = false
    private var closed = false
    private var errorMessage: String? = null
    private var diagnosticFailure: Throwable? = null

    @Volatile private var cancelStartRequested = false

    @Volatile private var startupThread: Thread? = null

    fun snapshot(): DesktopProxyConnection.Snapshot = synchronized(lock) {
        val state = runner?.state()
        val vpnState = when {
            operationPending && !disconnecting -> DesktopVpnController.State.STARTING
            disconnecting -> DesktopVpnController.State.STOPPING
            state == SingboxPolicyTunRunner.State.Active && verified -> DesktopVpnController.State.VERIFIED
            state == SingboxPolicyTunRunner.State.Active -> DesktopVpnController.State.ACTIVE_UNVERIFIED
            state == SingboxPolicyTunRunner.State.Starting -> DesktopVpnController.State.STARTING
            state == SingboxPolicyTunRunner.State.Stopping -> DesktopVpnController.State.STOPPING
            state is SingboxPolicyTunRunner.State.Failed -> DesktopVpnController.State.FAILED
            pendingTargets.isNotEmpty() -> DesktopVpnController.State.FAILED
            else -> DesktopVpnController.State.STOPPED
        }
        DesktopProxyConnection.Snapshot(
            state = vpnState,
            operationPending = operationPending,
            disconnecting = disconnecting,
            engineId = engineId,
            errorMessage = errorMessage?.let {
                DesktopConnectionDiagnostics.sanitizeMessage(it, "The desktop routing policy failed.")
            } ?: (state as? SingboxPolicyTunRunner.State.Failed)?.message?.let {
                DesktopConnectionDiagnostics.sanitizeMessage(it, "The desktop routing policy failed.")
            },
            liveEngineIds = liveEngineIds.takeIf { state == SingboxPolicyTunRunner.State.Active }.orEmpty(),
            diagnosticFailure = diagnosticFailure,
            activeProxyEndpoint = activeProxyEndpoint.takeIf {
                vpnState.isActive()
            },
        )
    }

    val currentPolicySession: PolicySession?
        get() = synchronized(lock) { policySession }

    fun attachProbe(session: PolicySession, job: Job): Boolean = synchronized(lock) {
        val runtimeBusy = verified || operationPending || closed
        if (policySession !== session || session.probe != null || runtimeBusy) {
            return@synchronized false
        }
        session.probe = job
        true
    }

    fun markVerified(): Boolean = markVerified(null, null)

    fun markVerified(
        expected: PolicySession?,
        result: LinuxPolicyProbeResult? = null,
    ): Boolean = synchronized(lock) {
        if (expected != null && policySession !== expected) return@synchronized false
        if (result is LinuxPolicyProbeResult.Failed) return@synchronized false
        if (operationPending || disconnecting || runner?.state() != SingboxPolicyTunRunner.State.Active) {
            return@synchronized false
        }
        if (expected != null) expected.probeResult = result
        verified = true
        true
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
    ): CompletableFuture<DesktopProxyConnection.StartOutcome> {
        val outcome = CompletableFuture<DesktopProxyConnection.StartOutcome>()
        synchronized(lock) {
            if (closed || operationPending || runner != null || pendingTargets.isNotEmpty()) {
                outcome.complete(DesktopProxyConnection.StartOutcome.Rejected)
                return outcome
            }
            operationPending = true
            disconnecting = false
            engineId = routingEngineId
            liveEngineIds = emptyList()
            activeProxyEndpoint = null
            verified = false
            errorMessage = null
            diagnosticFailure = null
            cancelStartRequested = false
        }
        executor.execute {
            val currentThread = Thread.currentThread()
            startupThread = currentThread
            val liveTargets = mutableListOf<PolicyTunTarget>()
            var activeRunner: SingboxPolicyTunRunner? = null
            var targetOwnershipTransferred = false
            val startupOutcome = try {
                liveTargets += PolicyTunTargetProxy.start(engine, configJson, upstreamHosts, routingEngineId)
                additionalTargetFactories.forEach { factory ->
                    require(factory.engineId !in liveTargets.map(PolicyTunTarget::engineId)) {
                        "A routing engine target was requested more than once."
                    }
                    val target = factory.create()
                    liveTargets += target
                    require(target.engineId == factory.engineId) {
                        "A routing target factory returned a different engine identifier."
                    }
                }
                activeRunner = runnerFactory()
                val routing = policyStore.loadConfig()
                // Verification runs on the legacy view; v3 configs pin the probe hosts to the active engine.
                val policy = legacyProbePolicy()
                val config = SingboxPolicyTunConfig.build(
                    routing,
                    liveTargets.first(),
                    liveTargets,
                    ipv6Enabled,
                    dnsServerAddress,
                    ruleSetFiles = ruleSetFiles,
                    probeHosts = PROBE_HOSTS,
                )
                targetOwnershipTransferred = true
                val result = activeRunner.start(config, liveTargets, bypassLan, consentHandover, ipv6Enabled)
                if (cancelStartRequested) throw kotlinx.coroutines.CancellationException("Connection cancelled")
                synchronized(lock) {
                    if (result == SingboxPolicyTunRunner.State.Active || activeRunner.hasPendingCleanup()) {
                        runner = activeRunner
                        liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                        activeProxyEndpoint = if (result == SingboxPolicyTunRunner.State.Active) {
                            policySession = PolicySession(policy, checkNotNull(engineId), dnsServerAddress)
                            localProxyEndpointFor(liveTargets.firstOrNull())
                        } else {
                            null
                        }
                        activeRunner = null
                    }
                    if (result != SingboxPolicyTunRunner.State.Active) {
                        val failed = result as? SingboxPolicyTunRunner.State.Failed
                        errorMessage = DesktopConnectionDiagnostics.sanitizeMessage(
                            failed?.message,
                            "The desktop routing policy did not become active.",
                        )
                        recordDiagnosticFailure(failed?.failure)
                    }
                }
                if (result != SingboxPolicyTunRunner.State.Active && runner == null) {
                    activeRunner?.close()
                    if (activeRunner?.state() != SingboxPolicyTunRunner.State.Stopped) {
                        synchronized(lock) {
                            runner = activeRunner
                            liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                        }
                        activeRunner = null
                    }
                }
                val snapshot = snapshot()
                if (result == SingboxPolicyTunRunner.State.Active) {
                    DesktopProxyConnection.StartOutcome.Started
                } else {
                    DesktopProxyConnection.StartOutcome.Failed(
                        snapshot.errorMessage ?: "The desktop routing policy did not become active.",
                        cleanupComplete = runner == null,
                        failure = snapshot.diagnosticFailure,
                    )
                }
            } catch (failure: Throwable) {
                handleStartupFailure(
                    failure,
                    activeRunner,
                    if (targetOwnershipTransferred) emptyList() else liveTargets,
                )
            } finally {
                synchronized(lock) {
                    operationPending = false
                    cancelStartRequested = false
                    if (startupThread === currentThread) startupThread = null
                }
            }
            outcome.complete(startupOutcome)
        }
        return outcome
    }

    fun startTargets(
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean,
        targetFactories: List<PolicyTunTargetFactory> = emptyList(),
        activeEngineId: String? = null,
        consentHandover: Boolean = false,
        ipv6Enabled: Boolean = true,
        dnsServerAddress: String = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
    ): CompletableFuture<DesktopProxyConnection.StartOutcome> {
        val outcome = CompletableFuture<DesktopProxyConnection.StartOutcome>()
        synchronized(lock) {
            if (closed ||
                operationPending ||
                runner != null ||
                pendingTargets.isNotEmpty() ||
                (targets.isEmpty() && targetFactories.isEmpty())
            ) {
                outcome.complete(DesktopProxyConnection.StartOutcome.Rejected)
                return outcome
            }
            operationPending = true
            disconnecting = false
            engineId = activeEngineId ?: targets.firstOrNull()?.engineId ?: targetFactories.first().engineId
            liveEngineIds = emptyList()
            activeProxyEndpoint = null
            errorMessage = null
            diagnosticFailure = null
            cancelStartRequested = false
        }
        executor.execute {
            val currentThread = Thread.currentThread()
            startupThread = currentThread
            var activeRunner: SingboxPolicyTunRunner? = null
            val liveTargets = targets.toMutableList()
            var targetOwnershipTransferred = false
            val startupOutcome = try {
                targetFactories.forEach { factory ->
                    require(factory.engineId !in liveTargets.map(PolicyTunTarget::engineId)) {
                        "A routing engine target was requested more than once."
                    }
                    val target = factory.create()
                    liveTargets += target
                    require(target.engineId == factory.engineId) {
                        "A routing target factory returned a different engine identifier."
                    }
                }
                if (cancelStartRequested) throw kotlinx.coroutines.CancellationException("Connection cancelled")
                activeRunner = runnerFactory()
                val routing = policyStore.loadConfig()
                // Verification runs on the legacy view; v3 configs pin the probe hosts to the active engine.
                val policy = legacyProbePolicy()
                val config = SingboxPolicyTunConfig.build(
                    routing,
                    liveTargets.first(),
                    liveTargets,
                    ipv6Enabled,
                    dnsServerAddress,
                    ruleSetFiles = ruleSetFiles,
                    probeHosts = PROBE_HOSTS,
                )
                targetOwnershipTransferred = true
                val result = activeRunner.start(config, liveTargets, bypassLan, consentHandover, ipv6Enabled)
                if (cancelStartRequested) throw kotlinx.coroutines.CancellationException("Connection cancelled")
                synchronized(lock) {
                    if (result == SingboxPolicyTunRunner.State.Active || activeRunner.hasPendingCleanup()) {
                        runner = activeRunner
                        liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                        activeProxyEndpoint = if (result == SingboxPolicyTunRunner.State.Active) {
                            policySession = PolicySession(policy, checkNotNull(engineId), dnsServerAddress)
                            localProxyEndpointFor(liveTargets.firstOrNull())
                        } else {
                            null
                        }
                        activeRunner = null
                    }
                    if (result != SingboxPolicyTunRunner.State.Active) {
                        val failed = result as? SingboxPolicyTunRunner.State.Failed
                        errorMessage = failed?.message
                            ?: "The desktop routing policy did not become active."
                        recordDiagnosticFailure(failed?.failure)
                    }
                }
                if (result != SingboxPolicyTunRunner.State.Active && runner == null) {
                    activeRunner?.close()
                    if (activeRunner?.state() != SingboxPolicyTunRunner.State.Stopped) {
                        synchronized(lock) {
                            runner = activeRunner
                            liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                        }
                        activeRunner = null
                    }
                }
                val snapshot = snapshot()
                if (result == SingboxPolicyTunRunner.State.Active) {
                    DesktopProxyConnection.StartOutcome.Started
                } else {
                    DesktopProxyConnection.StartOutcome.Failed(
                        snapshot.errorMessage ?: "The desktop routing policy did not become active.",
                        cleanupComplete = runner == null,
                        failure = snapshot.diagnosticFailure,
                    )
                }
            } catch (failure: Throwable) {
                handleStartupFailure(
                    failure,
                    activeRunner,
                    if (targetOwnershipTransferred) emptyList() else liveTargets,
                )
            } finally {
                synchronized(lock) {
                    operationPending = false
                    cancelStartRequested = false
                    if (startupThread === currentThread) startupThread = null
                }
            }
            outcome.complete(startupOutcome)
        }
        return outcome
    }

    private fun handleStartupFailure(
        failure: Throwable,
        activeRunner: SingboxPolicyTunRunner?,
        unownedTargets: List<PolicyTunTarget>,
    ): DesktopProxyConnection.StartOutcome {
        val retainedRunner = activeRunner?.takeUnless {
            val closeFailure = runCatching { it.close() }.exceptionOrNull()
            val runnerFailure = (it.state() as? SingboxPolicyTunRunner.State.Failed)?.failure
            addSuppressedFailure(failure, closeFailure ?: runnerFailure)
            closeFailure == null &&
                it.state() == SingboxPolicyTunRunner.State.Stopped &&
                !it.hasPendingCleanup()
        }
        val retainedTargets = closeUnownedTargets(unownedTargets)
        if (cancelStartRequested && retainedRunner == null && retainedTargets.isEmpty()) {
            return synchronized(lock) {
                runner = null
                pendingTargets = emptyList()
                engineId = null
                liveEngineIds = emptyList()
                activeProxyEndpoint = null
                errorMessage = null
                diagnosticFailure = null
                DesktopProxyConnection.StartOutcome.Cancelled
            }
        }
        val message = DesktopConnectionDiagnostics.sanitizeMessage(
            failure.message,
            "The desktop routing policy could not start.",
        )
        return synchronized(lock) {
            if (retainedRunner != null) runner = retainedRunner
            activeProxyEndpoint = null
            pendingTargets = retainedTargets
            errorMessage = message
            recordDiagnosticFailure(failure)
            DesktopProxyConnection.StartOutcome.Failed(
                message,
                runner == null && pendingTargets.isEmpty(),
                failure,
            )
        }
    }

    fun cancelConnect(): Boolean = synchronized(lock) {
        policySession?.probe?.takeIf { it.isActive }?.let {
            it.cancel()
            return@synchronized true
        }
        if (!operationPending || disconnecting) return@synchronized false
        cancelStartRequested = true
        startupThread?.interrupt()
        LinuxHelperSessionBroker.cancelPendingStartsAsync(setOf("singbox-tun", "routes"))
        true
    }

    private fun closeUnownedTargets(targets: List<PolicyTunTarget>): List<PolicyTunTarget> =
        targets.asReversed().filter { target -> runCatching { target.close() }.isFailure }.asReversed()

    private fun recordDiagnosticFailure(failure: Throwable?) {
        if (failure == null) return
        val primary = diagnosticFailure
        if (primary == null) {
            diagnosticFailure = failure
        } else {
            addSuppressedFailure(primary, failure)
        }
    }

    fun disconnect(): CompletableFuture<Boolean> = disconnectSession(null)

    fun disconnectSession(expected: PolicySession?): CompletableFuture<Boolean> =
        checkNotNull(beginDisconnect(expected, null))

    // A settings screen can still show the previous monitor tick. Decide ownership and claim
    // cleanup under the same lock. Only a non-owner should disconnect its standalone engine.
    fun disconnectIfOwnedBy(owner: String): CompletableFuture<Boolean>? = beginDisconnect(null, owner)

    private fun beginDisconnect(expected: PolicySession?, owner: String?): CompletableFuture<Boolean>? {
        val result = CompletableFuture<Boolean>()
        val pendingProbe: Job?
        synchronized(lock) {
            if (owner != null && engineId != owner) return null
            if (operationPending || (expected != null && expected !== policySession)) {
                result.complete(false)
                return result
            }
            if (runner == null && pendingTargets.isEmpty()) {
                engineId = null
                liveEngineIds = emptyList()
                activeProxyEndpoint = null
                errorMessage = null
                result.complete(true)
                return result
            }
            pendingProbe = policySession?.probe
            policySession = null
            operationPending = true
            disconnecting = true
            verified = false
            errorMessage = null
        }
        // Keep the protected routes in place until the bound probe has stopped using them.
        if (pendingProbe != null && !pendingProbe.isCompleted) {
            pendingProbe.cancel()
            pendingProbe.invokeOnCompletion { scheduleDisconnect(result) }
        } else {
            scheduleDisconnect(result)
        }
        return result
    }

    private fun scheduleDisconnect(result: CompletableFuture<Boolean>) {
        executor.execute {
            var stopped = false
            try {
                val active = synchronized(lock) { runner }
                active?.close()
                if (active == null || active.state() == SingboxPolicyTunRunner.State.Stopped) {
                    val retainedTargets = closeUnownedTargets(synchronized(lock) { pendingTargets })
                    synchronized(lock) {
                        runner = null
                        pendingTargets = retainedTargets
                        stopped = retainedTargets.isEmpty()
                        if (stopped) {
                            engineId = null
                            liveEngineIds = emptyList()
                            activeProxyEndpoint = null
                            verified = false
                        }
                        errorMessage = if (stopped) null else "Policy target cleanup failed; retry disconnect."
                    }
                } else {
                    synchronized(lock) {
                        errorMessage = DesktopConnectionDiagnostics.sanitizeMessage(
                            (active?.state() as? SingboxPolicyTunRunner.State.Failed)?.message,
                            "Policy route cleanup failed; retry disconnect.",
                        )
                        recordDiagnosticFailure(
                            (active?.state() as? SingboxPolicyTunRunner.State.Failed)?.failure,
                        )
                    }
                }
            } catch (failure: Throwable) {
                synchronized(lock) {
                    errorMessage = DesktopConnectionDiagnostics.sanitizeMessage(
                        failure.message,
                        "Policy route cleanup failed; retry disconnect.",
                    )
                    recordDiagnosticFailure(failure)
                }
            } finally {
                synchronized(lock) {
                    operationPending = false
                    disconnecting = false
                }
                result.complete(stopped)
            }
        }
    }

    fun stopAndClose(timeoutSeconds: Long = 20): Boolean {
        val stopped = try {
            disconnect().get(timeoutSeconds, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (failure: Exception) {
            DesktopApplicationExceptionLogging.recordCaught("Routing", "Stop routing policy", failure)
            false
        }
        if (stopped) {
            synchronized(lock) { closed = true }
            executor.shutdown()
        }
        return stopped
    }

    override fun close() {
        stopAndClose()
    }
}

private fun addSuppressedFailure(primary: Throwable, secondary: Throwable?) {
    if (secondary != null && primary !== secondary && primary.suppressed.none { it === secondary }) {
        primary.addSuppressed(secondary)
    }
}

private fun DesktopVpnController.State.isActive(): Boolean =
    this == DesktopVpnController.State.ACTIVE_UNVERIFIED || this == DesktopVpnController.State.VERIFIED

/** Connectivity-probe hosts; every routing config sends them through the active engine. */
internal val PROBE_HOSTS: List<String> =
    DesktopInternetVerifier.DEFAULT_ENDPOINTS.map { java.net.URI(it).host }.distinct()
