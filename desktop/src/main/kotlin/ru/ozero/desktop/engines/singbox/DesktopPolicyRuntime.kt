package ru.ozero.desktop.engines.singbox

import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore

/** Owns the policy classifier, all selected engine targets, and their shared route lease. */
internal class DesktopPolicyRuntime(
    private val policyStore: DesktopRoutingPolicyStore,
    private val runnerFactory: () -> SingboxPolicyTunRunner = SingboxPolicyTunRunner::extractBundled,
) : AutoCloseable {
    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ozero-desktop-policy-runtime").apply { isDaemon = false }
    }
    private var runner: SingboxPolicyTunRunner? = null
    private var engineId: String? = null
    private var liveEngineIds: List<String> = emptyList()
    private var operationPending = false
    private var disconnecting = false
    private var closed = false
    private var errorMessage: String? = null

    fun snapshot(): DesktopProxyConnection.Snapshot = synchronized(lock) {
        val state = runner?.state()
        val vpnState = when {
            operationPending && !disconnecting -> DesktopVpnController.State.STARTING
            disconnecting -> DesktopVpnController.State.STOPPING
            state == SingboxPolicyTunRunner.State.Active -> DesktopVpnController.State.ACTIVE_UNVERIFIED
            state == SingboxPolicyTunRunner.State.Starting -> DesktopVpnController.State.STARTING
            state == SingboxPolicyTunRunner.State.Stopping -> DesktopVpnController.State.STOPPING
            state is SingboxPolicyTunRunner.State.Failed -> DesktopVpnController.State.FAILED
            else -> DesktopVpnController.State.STOPPED
        }
        DesktopProxyConnection.Snapshot(
            state = vpnState,
            operationPending = operationPending,
            disconnecting = disconnecting,
            engineId = engineId,
            errorMessage = errorMessage ?: (state as? SingboxPolicyTunRunner.State.Failed)?.message,
            liveEngineIds = liveEngineIds.takeIf { state == SingboxPolicyTunRunner.State.Active }.orEmpty(),
        )
    }

    fun connectWithOutcome(
        engine: DesktopProxyEngine,
        configJson: String,
        upstreamHosts: List<String>,
        bypassLan: Boolean,
        routingEngineId: String = engine.id,
        additionalTargetFactories: List<PolicyTunTargetFactory> = emptyList(),
    ): CompletableFuture<DesktopProxyConnection.StartOutcome> {
        val outcome = CompletableFuture<DesktopProxyConnection.StartOutcome>()
        synchronized(lock) {
            if (closed || operationPending || runner != null) {
                outcome.complete(DesktopProxyConnection.StartOutcome.Rejected)
                return outcome
            }
            operationPending = true
            disconnecting = false
            engineId = routingEngineId
            liveEngineIds = emptyList()
            errorMessage = null
        }
        executor.execute {
            val liveTargets = mutableListOf<PolicyTunTarget>()
            var activeRunner: SingboxPolicyTunRunner? = null
            var targetOwnershipTransferred = false
            try {
                liveTargets += PolicyTunTargetProxy.start(engine, configJson, upstreamHosts, routingEngineId)
                additionalTargetFactories.forEach { factory ->
                    require(factory.engineId !in liveTargets.map(PolicyTunTarget::engineId)) {
                        "A routing engine target was requested more than once."
                    }
                    val target = factory.create()
                    if (target.engineId != factory.engineId) {
                        target.close()
                        throw IllegalStateException("A routing target factory returned a different engine identifier.")
                    }
                    liveTargets += target
                }
                activeRunner = runnerFactory()
                val policy = policyStore.load()
                val config = SingboxPolicyTunConfig.build(policy, liveTargets.first(), liveTargets, bypassLan)
                targetOwnershipTransferred = true
                val result = activeRunner.start(config, liveTargets, bypassLan)
                synchronized(lock) {
                    if (result == SingboxPolicyTunRunner.State.Active || activeRunner.hasPendingCleanup()) {
                        runner = activeRunner
                        liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                        activeRunner = null
                    }
                    if (result != SingboxPolicyTunRunner.State.Active) {
                        errorMessage = (result as? SingboxPolicyTunRunner.State.Failed)?.message
                            ?: "The desktop routing policy did not become active."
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
                outcome.complete(
                    if (result == SingboxPolicyTunRunner.State.Active) DesktopProxyConnection.StartOutcome.Started
                    else DesktopProxyConnection.StartOutcome.Failed(
                        snapshot.errorMessage ?: "The desktop routing policy did not become active.",
                        cleanupComplete = runner == null,
                    ),
                )
            } catch (failure: Throwable) {
                val complete = runCatching {
                    activeRunner?.close()
                    if (activeRunner?.hasPendingCleanup() == true ||
                        (activeRunner != null && activeRunner.state() != SingboxPolicyTunRunner.State.Stopped)
                    ) {
                        synchronized(lock) { runner = activeRunner }
                        activeRunner = null
                        false
                    } else {
                        if (!targetOwnershipTransferred) liveTargets.asReversed().forEach(PolicyTunTarget::close)
                        true
                    }
                }.getOrDefault(false)
                synchronized(lock) {
                    errorMessage = failure.message ?: "The desktop routing policy could not start."
                }
                outcome.complete(DesktopProxyConnection.StartOutcome.Failed(errorMessage.orEmpty(), complete))
            } finally {
                synchronized(lock) { operationPending = false }
            }
        }
        return outcome
    }

    fun startTargets(
        targets: List<PolicyTunTarget>,
        bypassLan: Boolean,
        targetFactories: List<PolicyTunTargetFactory> = emptyList(),
        activeEngineId: String? = null,
    ): CompletableFuture<DesktopProxyConnection.StartOutcome> {
        val outcome = CompletableFuture<DesktopProxyConnection.StartOutcome>()
        synchronized(lock) {
            if (closed || operationPending || runner != null || (targets.isEmpty() && targetFactories.isEmpty())) {
                outcome.complete(DesktopProxyConnection.StartOutcome.Rejected)
                return outcome
            }
            operationPending = true
            disconnecting = false
            engineId = activeEngineId ?: targets.firstOrNull()?.engineId ?: targetFactories.first().engineId
            liveEngineIds = emptyList()
            errorMessage = null
        }
        executor.execute {
            var activeRunner: SingboxPolicyTunRunner? = null
            val liveTargets = targets.toMutableList()
            var targetOwnershipTransferred = false
            try {
                targetFactories.forEach { factory ->
                    require(factory.engineId !in liveTargets.map(PolicyTunTarget::engineId)) {
                        "A routing engine target was requested more than once."
                    }
                    val target = factory.create()
                    if (target.engineId != factory.engineId) {
                        target.close()
                        throw IllegalStateException("A routing target factory returned a different engine identifier.")
                    }
                    liveTargets += target
                }
                activeRunner = runnerFactory()
                val policy = policyStore.load()
                val config = SingboxPolicyTunConfig.build(policy, liveTargets.first(), liveTargets, bypassLan)
                targetOwnershipTransferred = true
                val result = activeRunner.start(config, liveTargets, bypassLan)
                synchronized(lock) {
                    if (result == SingboxPolicyTunRunner.State.Active || activeRunner.hasPendingCleanup()) {
                        runner = activeRunner
                        liveEngineIds = liveTargets.map(PolicyTunTarget::engineId)
                        activeRunner = null
                    }
                    if (result != SingboxPolicyTunRunner.State.Active) {
                        errorMessage = (result as? SingboxPolicyTunRunner.State.Failed)?.message
                            ?: "The desktop routing policy did not become active."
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
                outcome.complete(
                    if (result == SingboxPolicyTunRunner.State.Active) DesktopProxyConnection.StartOutcome.Started
                    else DesktopProxyConnection.StartOutcome.Failed(
                        snapshot.errorMessage ?: "The desktop routing policy did not become active.",
                        cleanupComplete = runner == null,
                    ),
                )
            } catch (failure: Throwable) {
                val complete = runCatching {
                    activeRunner?.close()
                    if (activeRunner?.hasPendingCleanup() == true ||
                        (activeRunner != null && activeRunner.state() != SingboxPolicyTunRunner.State.Stopped)
                    ) {
                        synchronized(lock) { runner = activeRunner }
                        activeRunner = null
                        false
                    } else {
                        if (!targetOwnershipTransferred) liveTargets.asReversed().forEach(PolicyTunTarget::close)
                        true
                    }
                }.getOrDefault(false)
                synchronized(lock) {
                    errorMessage = failure.message ?: "The desktop routing policy could not start."
                }
                outcome.complete(DesktopProxyConnection.StartOutcome.Failed(errorMessage.orEmpty(), complete))
            } finally {
                synchronized(lock) { operationPending = false }
            }
        }
        return outcome
    }

    fun disconnect(): CompletableFuture<Boolean> {
        val result = CompletableFuture<Boolean>()
        synchronized(lock) {
            if (operationPending) {
                result.complete(false)
                return result
            }
            if (runner == null) {
                engineId = null
                liveEngineIds = emptyList()
                errorMessage = null
                result.complete(true)
                return result
            }
            operationPending = true
            disconnecting = true
            errorMessage = null
        }
        executor.execute {
            var stopped = false
            try {
                val active = synchronized(lock) { runner }
                stopped = active?.stop() == SingboxPolicyTunRunner.State.Stopped
                if (stopped) {
                    active?.close()
                    synchronized(lock) {
                        runner = null
                        engineId = null
                        liveEngineIds = emptyList()
                        errorMessage = null
                    }
                } else {
                    synchronized(lock) {
                        errorMessage = (active?.state() as? SingboxPolicyTunRunner.State.Failed)?.message
                            ?: "Policy route cleanup failed; retry disconnect."
                    }
                }
            } catch (failure: Throwable) {
                synchronized(lock) { errorMessage = failure.message ?: "Policy route cleanup failed; retry disconnect." }
            } finally {
                synchronized(lock) {
                    operationPending = false
                    disconnecting = false
                }
                result.complete(stopped)
            }
        }
        return result
    }

    fun stopAndClose(timeoutSeconds: Long = 20): Boolean {
        val stopped = runCatching { disconnect().get(timeoutSeconds, TimeUnit.SECONDS) }.getOrDefault(false)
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
