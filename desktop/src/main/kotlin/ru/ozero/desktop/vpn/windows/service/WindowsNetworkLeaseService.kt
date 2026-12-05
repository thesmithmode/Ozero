package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.routing.RouteInputs
import java.util.UUID

/** Identity is derived by the pipe transport from the connected process token, never from IPC data. */
internal data class WindowsPipeCaller(
    val userSid: String,
    val sessionId: Int,
    val processId: Int,
    val local: Boolean,
) {
    fun requireInteractiveLocal() {
        require(
            local && sessionId > 0 && processId > 0 && userSid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+")),
        ) {
            "The broker accepts only authenticated local interactive callers"
        }
    }
}

internal interface WindowsNetworkLeaseJournal {
    /** Must durably record intent before a configurator can mutate routes, DNS, or WFP state. */
    fun persistPending(leaseId: UUID, ownerSid: String, plan: RoutePlan)
    fun markActive(leaseId: UUID)
    fun clear(leaseId: UUID)
}

internal interface WindowsFailureJournal {
    fun recordFailure(category: String, failure: Throwable)
}

internal fun interface WindowsWarpFlowLeaseBackend {
    fun permit(flow: WindowsEgressGuard.WarpTelegramFlow): AutoCloseable
}

internal interface WindowsWarpTunnelJournal {
    fun persistWarpPending(leaseId: UUID, ownerSid: String, tunnelName: String)
    fun markWarpActive(leaseId: UUID)
    fun clearWarp(leaseId: UUID)
    fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend)
}

internal interface WindowsWarpTunnelBackend {
    fun validateAndBuildPlan(configIni: String, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean): RoutePlan
    fun install(configIni: String, tunnelName: String): AutoCloseable

    /** Idempotently removes only the tunnel whose name and runtime directory are service generated. */
    fun recover(tunnelName: String)
}

internal interface WindowsHevServiceProcess : AutoCloseable {
    fun isAlive(): Boolean
    fun awaitExit(timeoutMillis: Long): Boolean
    fun exitCodeOrNull(): Int?
    fun diagnosticTail(): String = ""
}

internal fun interface WindowsHevTunnelBackend {
    fun start(request: WindowsNetworkBrokerProtocol.Request.StartHev): WindowsHevServiceProcess
    fun recoverBeforeNetworkRestoration() = Unit
}

internal class WindowsHevStartFailure(
    val retainedProcess: WindowsHevServiceProcess,
    cause: Throwable,
) : IllegalStateException("HEV startup failed and its service process remains owned", cause)

/** Service-owned route lease registry. A single system-wide lease avoids ambiguous overlapping DNS/WFP ownership. */
internal class WindowsNetworkLeaseService(
    private val configurator: RouteConfigurator,
    private val journal: WindowsNetworkLeaseJournal,
    private val flowBackend: WindowsWarpFlowLeaseBackend = WindowsWarpFlowLeaseBackend { flow ->
        WindowsEgressGuard.permitWarpTelegramFlow(flow)
    },
    private val warpJournal: WindowsWarpTunnelJournal? = null,
    private val warpBackend: WindowsWarpTunnelBackend? = null,
    private val hevBackend: WindowsHevTunnelBackend? = null,
) {
    private data class FlowLease(val id: UUID, val resource: AutoCloseable)
    private data class Lease(
        val id: UUID,
        val owner: WindowsPipeCaller,
        val plan: RoutePlan,
        val resource: AutoCloseable,
        val warp: Boolean = false,
        val warpEgressOnly: Boolean = false,
        var networkJournaled: Boolean = true,
        var warpTunnelName: String? = null,
        var policyAttachment: PolicyAttachment? = null,
        val hevProcess: WindowsHevServiceProcess? = null,
        val flows: MutableMap<UUID, FlowLease> = mutableMapOf(),
    )
    private data class PolicyAttachment(
        val id: UUID,
        val plan: RoutePlan,
        var resource: AutoCloseable?,
        var ready: Boolean = true,
    )

    private var current: Lease? = null
    private var mutationInProgress = false

    @Synchronized
    fun start(caller: WindowsPipeCaller, leaseId: UUID, plan: RoutePlan) {
        caller.requireInteractiveLocal()
        require(plan.fwmark == null) { "Windows network service rejects Linux route plans" }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP Telegram routes require the typed WARP tunnel service operation"
        }
        check(current == null && !mutationInProgress) { "Another Windows network lease is active" }
        mutationInProgress = true
        var resource: AutoCloseable? = null
        try {
            journal.persistPending(leaseId, caller.userSid, plan)
            resource = configurator.activate(plan)
            journal.markActive(leaseId)
            current = Lease(leaseId, caller, plan, resource)
            resource = null
        } catch (failure: Throwable) {
            val retainedCleanup = (failure as? RouteConfigurationException)?.pendingCleanup
            if (retainedCleanup != null) {
                current = Lease(leaseId, caller, plan, retainedCleanup)
                try {
                    retainedCleanup.close()
                    journal.clear(leaseId)
                    current = null
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            } else if (resource == null && failure is RouteConfigurationException) {
                // The route configurator throws without a pending cleanup only after its own rollback completed.
                try {
                    journal.clear(leaseId)
                } catch (journalFailure: Throwable) {
                    failure.addSuppressed(journalFailure)
                }
            }
            if (resource != null) {
                val failedStartLease = Lease(leaseId, caller, plan, resource)
                current = failedStartLease
                try {
                    resource.close()
                    journal.clear(leaseId)
                    current = null
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                }
            }
            throw failure
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun startWarp(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
    ): String {
        caller.requireInteractiveLocal()
        require(!egressOnly || !bypassLan) { "WARP egress mode cannot bypass LAN" }
        val backend = checkNotNull(warpBackend) { "Windows WARP service backend is unavailable" }
        val tunnelJournal = checkNotNull(warpJournal) { "Windows WARP service journal is unavailable" }
        check(current == null && !mutationInProgress) { "Another Windows network lease is active" }
        val tunnelName = "ozero" + UUID.randomUUID().toString().replace("-", "").take(9)
        val plan = backend.validateAndBuildPlan(configIni, tunnelName, bypassLan, egressOnly)
        require(
            plan.interfaceName == tunnelName &&
                plan.fwmark == null &&
                plan.egressOnly == egressOnly &&
                plan.bypassLan == bypassLan,
        ) {
            "Windows WARP backend returned a plan outside its service-owned tunnel identity"
        }
        mutationInProgress = true
        var tunnel: AutoCloseable? = null
        var routes: AutoCloseable? = null
        var routeJournalWritten = false
        var warpJournalWritten = false
        try {
            tunnelJournal.persistWarpPending(leaseId, caller.userSid, tunnelName)
            warpJournalWritten = true
            tunnel = backend.install(configIni, tunnelName)
            if (!egressOnly) {
                journal.persistPending(leaseId, caller.userSid, plan)
                routeJournalWritten = true
                routes = configurator.activate(plan)
                journal.markActive(leaseId)
            }
            tunnelJournal.markWarpActive(leaseId)
            val activeTunnel = checkNotNull(tunnel)
            val activeRoutes = routes
            val resource = AutoCloseable {
                activeTunnel.close()
                activeRoutes?.close()
            }
            current = Lease(
                leaseId, caller, plan, resource,
                warp = true,
                warpEgressOnly = egressOnly,
                networkJournaled = routeJournalWritten,
                warpTunnelName = tunnelName,
            )
            tunnel = null
            routes = null
            return tunnelName
        } catch (failure: Throwable) {
            var cleanupComplete = true
            val routeResource = routes ?: (failure as? RouteConfigurationException)?.pendingCleanup
            var tunnelStopped = false
            if (tunnel != null) {
                runCatching(tunnel::close).onSuccess { tunnelStopped = true }.onFailure {
                    cleanupComplete = false
                    failure.addSuppressed(it)
                }
            } else if (warpJournalWritten) {
                runCatching { backend.recover(tunnelName) }.onSuccess { tunnelStopped = true }.onFailure {
                    cleanupComplete = false
                    failure.addSuppressed(it)
                }
            }
            if (routeResource != null && tunnelStopped) {
                runCatching(routeResource::close).onFailure {
                    cleanupComplete = false
                    failure.addSuppressed(it)
                }
            }
            if (cleanupComplete && warpJournalWritten) {
                runCatching { tunnelJournal.clearWarp(leaseId) }.onFailure {
                    cleanupComplete = false
                    failure.addSuppressed(it)
                }
            }
            if (cleanupComplete && routeJournalWritten) {
                runCatching { journal.clear(leaseId) }.onFailure {
                    cleanupComplete = false
                    failure.addSuppressed(it)
                }
            }
            if (!cleanupComplete) {
                val retainedTunnel = tunnel
                val retainedRoute = routeResource
                current = Lease(
                    leaseId,
                    caller,
                    plan,
                    AutoCloseable {
                        if (retainedTunnel != null) retainedTunnel.close() else backend.recover(tunnelName)
                        retainedRoute?.close()
                    },
                    warp = true,
                )
            }
            throw failure
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun attachWarpPolicy(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        attachmentId: UUID,
        plan: RoutePlan,
    ) {
        caller.requireInteractiveLocal()
        val lease = requireOwnedLease(caller, leaseId)
        require(lease.warp && lease.warpEgressOnly) { "Policy routes require an active WARP egress lease" }
        require(lease.warpTunnelName != null && lease.policyAttachment == null) {
            "A WARP policy route is already attached or the tunnel identity is unavailable"
        }
        require(attachmentId != leaseId) { "WARP policy attachment identity must be distinct" }
        require(plan.fwmark == null && !plan.egressOnly && !plan.externalTunnel) {
            "WARP policy attachment must be an ordinary Windows policy route plan"
        }
        val tunnelName = checkNotNull(lease.warpTunnelName)
        require(plan.interfaceName != tunnelName) { "Policy tunnel identity must differ from WARP target identity" }
        val targetAliases = plan.warpTelegramRoutes.map { it.interfaceName }.distinct()
        require(targetAliases.size == 1 && targetAliases.single() == tunnelName) {
            "WARP policy routes must target the active service-owned tunnel"
        }
        check(!mutationInProgress) { "Windows network lease transition is already in progress" }
        mutationInProgress = true
        var resource: AutoCloseable? = null
        var journaled = false
        try {
            journal.persistPending(attachmentId, caller.userSid, plan)
            journaled = true
            resource = configurator.activate(plan)
            journal.markActive(attachmentId)
            lease.policyAttachment = PolicyAttachment(attachmentId, plan, resource)
            lease.networkJournaled = true
            resource = null
        } catch (failure: Throwable) {
            val cleanup = resource ?: (failure as? RouteConfigurationException)?.pendingCleanup
            if (cleanup != null) {
                var cleanupClosed = false
                try {
                    cleanup.close()
                    cleanupClosed = true
                    if (journaled) journal.clear(attachmentId)
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    lease.policyAttachment = PolicyAttachment(
                        attachmentId,
                        plan,
                        cleanup.takeUnless { cleanupClosed },
                        ready = false,
                    )
                    lease.networkJournaled = journaled
                }
            } else if (journaled) {
                runCatching { journal.clear(attachmentId) }.onFailure { cleanupFailure ->
                    failure.addSuppressed(cleanupFailure)
                    lease.policyAttachment = PolicyAttachment(attachmentId, plan, resource = null, ready = false)
                    lease.networkJournaled = true
                }
            }
            throw failure
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun detachWarpPolicy(caller: WindowsPipeCaller, leaseId: UUID, attachmentId: UUID) {
        caller.requireInteractiveLocal()
        val lease = requireOwnedLease(caller, leaseId)
        val attachment = lease.policyAttachment ?: return
        require(attachment.id == attachmentId) { "Unknown WARP policy attachment" }
        check(!mutationInProgress) { "Windows network lease transition is already in progress" }
        mutationInProgress = true
        try {
            closeFlowLeases(lease)
            clearPolicyAttachment(lease, attachment)
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun startHev(caller: WindowsPipeCaller, request: WindowsNetworkBrokerProtocol.Request.StartHev) {
        caller.requireInteractiveLocal()
        check(current == null && !mutationInProgress) { "Another Windows network lease is active" }
        val backend = checkNotNull(hevBackend) { "Windows HEV service backend is unavailable" }
        require(request.routePlan.interfaceName == request.interfaceName && request.routePlan.fwmark == null) {
            "HEV route plan must belong to its typed tunnel identity"
        }
        mutationInProgress = true
        var process: WindowsHevServiceProcess? = null
        var routes: AutoCloseable? = null
        var journalWritten = false
        try {
            journal.persistPending(request.leaseId, caller.userSid, request.routePlan)
            journalWritten = true
            process = backend.start(request)
            check(!process.awaitExit(request.startupGraceMillis)) {
                "HEV exited during service startup with code ${process.exitCodeOrNull()}"
            }
            check(process.isAlive()) { "HEV process did not remain alive after startup" }
            routes = configurator.activate(request.routePlan)
            journal.markActive(request.leaseId)
            val activeProcess = checkNotNull(process)
            val activeRoutes = checkNotNull(routes)
            current = Lease(
                request.leaseId,
                caller,
                request.routePlan,
                AutoCloseable {
                    activeProcess.close()
                    activeRoutes.close()
                },
                hevProcess = activeProcess,
            )
            process = null
            routes = null
        } catch (failure: Throwable) {
            var failedProcess = process ?: (failure as? WindowsHevStartFailure)?.retainedProcess
            var processStopped = failedProcess == null
            failedProcess?.let { started ->
                runCatching(started::close)
                    .onSuccess { processStopped = true }
                    .onFailure(failure::addSuppressed)
            }
            val routeResource = routes ?: (failure as? RouteConfigurationException)?.pendingCleanup
            var routesStopped = routeResource == null
            if (processStopped && routeResource != null) {
                runCatching(routeResource::close)
                    .onSuccess { routesStopped = true }
                    .onFailure(failure::addSuppressed)
            }
            if (processStopped && routesStopped && journalWritten) {
                runCatching { journal.clear(request.leaseId) }.onFailure(failure::addSuppressed)
            }
            if (!processStopped || !routesStopped) {
                val retainedProcess = failedProcess.takeUnless { processStopped }
                val retainedRoutes = routeResource
                current = Lease(
                    request.leaseId,
                    caller,
                    request.routePlan,
                    AutoCloseable {
                        retainedProcess?.close()
                        retainedRoutes?.close()
                    },
                    hevProcess = retainedProcess,
                )
                failedProcess = null
                process = null
                routes = null
            }
            throw failure
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun hevExitCode(caller: WindowsPipeCaller, leaseId: UUID): Int? {
        caller.requireInteractiveLocal()
        val lease = current ?: return null
        require(lease.owner == caller && lease.id == leaseId) { "HEV status request does not own the active lease" }
        val process = lease.hevProcess ?: return null
        val code = process.exitCodeOrNull()
        if (code != null) {
            val output = process.diagnosticTail().takeLast(4_096)
            (journal as? WindowsFailureJournal)?.recordFailure(
                "HEV_NATIVE",
                IllegalStateException(
                    "Service-owned HEV process exited with code $code" +
                        if (output.isBlank()) "" else "; native output: $output",
                ),
            )
        }
        return code
    }

    @Synchronized
    fun stop(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        val lease = current ?: return // Stop is idempotent after a completed cleanup.
        require(lease.owner == caller) { "Windows network lease belongs to another interactive process" }
        require(lease.id == leaseId) { "Unknown Windows network lease" }
        check(!mutationInProgress) { "Windows network lease transition is already in progress" }
        mutationInProgress = true
        try {
            closeFlowLeases(lease)
            lease.resource.close()
            val attachment = lease.policyAttachment
            attachment?.let { clearPolicyAttachment(lease, it) }
            if (lease.networkJournaled && attachment == null) journal.clear(lease.id)
            if (lease.warp) checkNotNull(warpJournal).clearWarp(lease.id)
            current = null
        } finally {
            mutationInProgress = false
        }
    }

    /** Called before the pipe starts listening; backend recovery restores orphaned routes/WFP/DNS. */
    @Synchronized
    fun recoverBeforeAcceptingClients(recover: () -> Unit) {
        recoverBeforeAcceptingClients(recoverWarpTunnel = {}, recoverNetworkState = recover)
    }

    @Synchronized
    fun recoverBeforeAcceptingClients(recoverWarpTunnel: () -> Unit, recoverNetworkState: () -> Unit) {
        recoverBeforeAcceptingClients(
            recoverHevProcesses = {},
            recoverWarpTunnel = recoverWarpTunnel,
            recoverNetworkState = recoverNetworkState,
        )
    }

    @Synchronized
    fun recoverBeforeAcceptingClients(
        recoverHevProcesses: () -> Unit,
        recoverWarpTunnel: () -> Unit,
        recoverNetworkState: () -> Unit,
    ) {
        check(current == null && !mutationInProgress)
        mutationInProgress = true
        try {
            recoverHevProcesses()
            // Stop service-owned tunnel processes while persistent WFP protections still cover their routes.
            recoverWarpTunnel()
            recoverNetworkState()
            journalRecoveryCompleted()
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun stopForServiceShutdown() {
        val lease = current ?: return
        check(!mutationInProgress) { "Windows network lease transition is already in progress" }
        mutationInProgress = true
        try {
            closeFlowLeases(lease)
            lease.resource.close()
            val attachment = lease.policyAttachment
            attachment?.let { clearPolicyAttachment(lease, it) }
            if (lease.networkJournaled && attachment == null) journal.clear(lease.id)
            if (lease.warp) checkNotNull(warpJournal).clearWarp(lease.id)
            current = null
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    fun releaseAfterPipeDisconnect(caller: WindowsPipeCaller) {
        val lease = current ?: return
        if (lease.owner != caller) return
        stop(caller, lease.id)
    }

    /** Retries a disconnect cleanup before the pipe accepts a new process identity. */
    @Synchronized
    fun retryDisconnectedOwnerCleanup() {
        if (current == null) {
            val journal = warpJournal ?: return
            val backend = warpBackend ?: return
            journal.recoverWarpTunnel(backend)
            return
        }
        stopForServiceShutdown()
    }

    @Synchronized
    fun permitWarpFlow(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        flowId: UUID,
        interfaceName: String,
        interfaceIndex: Int,
        localAddress: String,
        localPort: Int,
        remoteAddress: String,
    ) {
        caller.requireInteractiveLocal()
        val lease = requireOwnedLease(caller, leaseId)
        val attachment = lease.policyAttachment
        check(attachment == null || attachment.ready) { "WARP policy attachment cleanup is pending" }
        val policyPlan = attachment?.plan ?: lease.plan
        require(policyPlan.warpTelegramRoutes.any { it.interfaceName == interfaceName }) {
            "WARP flow interface is outside the active route lease"
        }
        require(interfaceIndex > 0 && localPort in 1..65_535) { "Invalid WARP flow socket identity" }
        val local = RouteInputs.ip(localAddress)
        val remote = RouteInputs.ip(remoteAddress)
        require(local.family == 4 && remote.family == 4) { "WARP Telegram flow must use IPv4" }
        require(policyPlan.warpTelegramRoutes.any { it.destinationPrefix == "${remote.literal}/32" }) {
            "WARP flow destination is outside the active route lease"
        }
        require(flowId !in lease.flows) { "WARP flow lease ID is already active" }
        val resource = flowBackend.permit(
            WindowsEgressGuard.WarpTelegramFlow(
                interfaceName = interfaceName,
                interfaceIndex = interfaceIndex,
                localAddress = local.literal,
                localPort = localPort,
                remoteAddress = remote.literal,
            ),
        )
        lease.flows[flowId] = FlowLease(flowId, resource)
    }

    @Synchronized
    fun releaseWarpFlow(caller: WindowsPipeCaller, leaseId: UUID, flowId: UUID) {
        caller.requireInteractiveLocal()
        val lease = current ?: return
        require(lease.owner == caller && lease.id == leaseId) { "WARP flow belongs to another network lease" }
        val flow = lease.flows[flowId] ?: return
        flow.resource.close()
        lease.flows.remove(flowId)
    }

    private fun requireOwnedLease(caller: WindowsPipeCaller, leaseId: UUID): Lease {
        val lease = current ?: throw IllegalStateException("No Windows route lease is active")
        require(lease.owner == caller && lease.id == leaseId) { "Request does not own the active Windows route lease" }
        return lease
    }

    private fun closeFlowLeases(lease: Lease) {
        lease.flows.values.toList().forEach { flow ->
            flow.resource.close()
            lease.flows.remove(flow.id)
        }
    }

    private fun clearPolicyAttachment(lease: Lease, attachment: PolicyAttachment) {
        attachment.ready = false
        attachment.resource?.let { resource ->
            resource.close()
            attachment.resource = null
        }
        journal.clear(attachment.id)
        lease.policyAttachment = null
        lease.networkJournaled = false
    }

    private fun journalRecoveryCompleted() {
        // The journal implementation may clear stale records only after backend recovery succeeds.
        (journal as? WindowsRecoverableNetworkLeaseJournal)?.clearRecovered()
    }
}

internal interface WindowsRecoverableNetworkLeaseJournal : WindowsNetworkLeaseJournal {
    fun clearRecovered()
}
