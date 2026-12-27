package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.settings.DesktopConnectionDiagnostics
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.RouteConfigurationException

/** Owns resources until the runtime accepts a started classifier or cleanup retains them. */
internal class PolicyRuntimeStartup(
    private val runtime: DesktopPolicyRuntime,
    private val targets: List<PolicyTunTarget>,
    private val targetFactories: List<PolicyTunTargetFactory>,
    private val bypassLan: Boolean,
    private val activeEngineId: String?,
    private val consentHandover: Boolean,
    private val ipv6Enabled: Boolean,
    private val dnsServerAddress: String,
    private val handoverIdentity: LinuxRouteHandoverIdentity?,
    private val autoStart: ProtectedAutoStart?,
    private val outcome: CompletableFuture<DesktopProxyConnection.StartOutcome>,
) {
    private lateinit var liveTargets: MutableList<PolicyTunTarget>
    private lateinit var startupResources: MutableList<PolicyTargetCleanup>
    private var activeRunner: SingboxPolicyTunRunner? = null
    private var targetOwnershipTransferred = false
    private val bootstrapFirst = autoStart?.previous == null &&
        (activeEngineId == "masque" || activeEngineId == "opera")

    fun execute() {
        runtime.executor.execute { run() }
    }

    private fun run() = with(runtime) {
        val currentThread = Thread.currentThread()
        startupThread = currentThread
        liveTargets = targets.toMutableList()
        startupResources = targets.map { PolicyTargetCleanup(it.engineId, it) }.toMutableList()
        val startupOutcome = try {
            start()
        } catch (failure: Throwable) {
            val failed = handleFailure(failure)
            finishAutoStartup(failed)
        } finally {
            synchronized(lock) {
                operationPending = false
                startupCommitted = false
                startingTargetIds = emptyList()
                cancelStartRequested = false
                if (startupThread === currentThread) startupThread = null
            }
        }
        outcome.complete(startupOutcome)
        Unit
    }

    private fun start(): DesktopProxyConnection.StartOutcome = with(runtime) {
        val stored = preparePolicyTargets(
            targetFactories, liveTargets, startupResources, activeEngineId,
            beforeStart = {
                prepareStartupRouting(
                    liveTargets, targetFactories, consentHandover, handoverIdentity,
                    policyStore, bypassLan, ruleSetFiles, autoStart,
                ) {
                    if (!bootstrapFirst) prepareGuard(it)
                }
            },
            isCancelled = { cancelStartRequested },
        )
        require(liveTargets.first().engineId == activeEngineId) {
            "The active routing engine does not match the first policy target."
        }
        val routing = stored.config
        requireCurrentRouting(policyStore, routing)
        if (autoStart != null && bootstrapFirst) prepareGuard(autoStart)
        val startedRunner = if (autoStart == null) runnerFactory() else autoProtection.runner()
        activeRunner = startedRunner
        val policy = stored.legacy ?: publicHealthProbePolicy(
            routing,
            liveTargets.first().engineId,
            requireProtectedDns = System.getProperty("os.name").startsWith("Windows", ignoreCase = true),
        )
        val config = SingboxPolicyTunConfig.build(
            routing, liveTargets.first(), liveTargets, ipv6Enabled, dnsServerAddress,
            ruleSetFiles = ruleSetFiles, probeHosts = PROBE_HOSTS,
        )
        targetOwnershipTransferred = true
        val result = startedRunner.start(
            config, liveTargets, bypassLan, consentHandover, ipv6Enabled, handoverIdentity,
        )
        checkRoutingUnchanged(policyStore, result, routing)
        val windowsLeaseVerifier = startedRunner.captureWindowsLeaseVerifier()
        commit(startedRunner, result, policy, windowsLeaseVerifier)
        releaseUnusedRunner()
        finishAutoStartup(policyStartupOutcome(result, snapshot(), cleanupComplete = runner == null))
    }

    private fun prepareGuard(request: ProtectedAutoStart) {
        try {
            runtime.autoProtection.prepare(request)
        } catch (failure: RouteConfigurationException) {
            failure.pendingCleanup?.let {
                startupResources += PolicyTargetCleanup(checkNotNull(activeEngineId), it)
            }
            throw failure
        }
    }

    private fun commit(
        startedRunner: SingboxPolicyTunRunner,
        result: SingboxPolicyTunRunner.State,
        policy: DesktopRoutingPolicy,
        windowsLeaseVerifier: (() -> String)?,
    ) = with(runtime) {
        synchronized(lock) {
            if (cancelStartRequested) throw kotlinx.coroutines.CancellationException("Connection cancelled")
            if (result == SingboxPolicyTunRunner.State.Active || startedRunner.hasPendingCleanup()) {
                runner = startedRunner
                liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                activeProxyEndpoint = if (result == SingboxPolicyTunRunner.State.Active) {
                    policySession = PolicySession(
                        policy,
                        checkNotNull(activeEngineId),
                        policyProbeDnsAddress(liveTargets.first(), dnsServerAddress),
                        policyRevisionProof(liveTargets, activeEngineId),
                        !checkNotNull(startedRunner.effectiveIpv6Enabled) && ipv6Enabled,
                        windowsLeaseVerifier,
                    )
                    localProxyEndpointFor(liveTargets.firstOrNull())
                } else {
                    null
                }
                activeRunner = null
            }
            if (result != SingboxPolicyTunRunner.State.Active) {
                val failed = result as? SingboxPolicyTunRunner.State.Failed
                errorMessage = DesktopConnectionDiagnostics.sanitizeFailure(
                    failed?.failure ?: failed?.message?.let { IllegalStateException(it) },
                    "The desktop routing policy did not become active.",
                )
                diagnostics.record(failed?.failure)
            }
            startupCommitted = true
        }
    }

    private fun releaseUnusedRunner() = with(runtime) {
        activeRunner?.let { unused ->
            if (!releaseRunner(unused, diagnostics::record)) {
                synchronized(lock) {
                    runner = unused
                    liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                }
            }
            activeRunner = null
        }
    }

    private fun finishAutoStartup(result: DesktopProxyConnection.StartOutcome): DesktopProxyConnection.StartOutcome =
        with(runtime) {
            if (!autoProtection.held || result == DesktopProxyConnection.StartOutcome.Started) return@with result
            if (!autoProtection.continuing && runner == null && pendingTargets.isEmpty()) {
                runCatching { autoProtection.release() }.onFailure(diagnostics::record)
            }
            if (!autoProtection.held) return@with result
            val failed = result as? DesktopProxyConnection.StartOutcome.Failed
            val message = failed?.message ?: "Состояние защиты не подтверждено. Нажмите «Отключить»."
            synchronized(lock) {
                engineId = activeEngineId
                errorMessage = message
            }
            DesktopProxyConnection.StartOutcome.Failed(message, false, failed?.failure)
        }

    private fun handleFailure(failure: Throwable): DesktopProxyConnection.StartOutcome = with(runtime) {
        val retainedRunner = activeRunner?.takeUnless { runner ->
            releaseRunner(runner) { addSuppressedFailure(failure, it) }
        }
        val unownedTargets = if (targetOwnershipTransferred) emptyList() else startupResources
        val retainedTargets = closeUnownedTargets(unownedTargets) { addSuppressedFailure(failure, it) }
        if (cancelStartRequested && retainedRunner == null && retainedTargets.isEmpty()) {
            return@with synchronized(lock) {
                runner = null
                pendingTargets = emptyList()
                engineId = null
                liveEngineIds = emptyList()
                activeProxyEndpoint = null
                errorMessage = null
                diagnostics.clear()
                DesktopProxyConnection.StartOutcome.Cancelled
            }
        }
        val message = DesktopConnectionDiagnostics.sanitizeFailure(
            failure, "The desktop routing policy could not start.",
        )
        synchronized(lock) {
            if (retainedRunner != null) runner = retainedRunner
            activeProxyEndpoint = null
            pendingTargets = retainedTargets
            errorMessage = message
            diagnostics.record(failure)
            DesktopProxyConnection.StartOutcome.Failed(message, runner == null && pendingTargets.isEmpty(), failure)
        }
    }
}
