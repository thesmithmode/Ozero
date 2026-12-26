package ru.ozero.desktop.vpn.windows.service

import ru.ozero.desktop.vpn.routing.RouteConfigurator
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsEgressGuard
import ru.ozero.desktop.vpn.routing.RouteInputs
import java.util.UUID

internal enum class WindowsVerifiedLeaseKind { WARP, HEV }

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
    fun persistWarpPending(
        leaseId: UUID,
        ownerSid: String,
        tunnelName: String,
        onStage: (WindowsWarpStartupStage) -> Unit,
    ) {
        runCatching { onStage(WindowsWarpStartupStage.PENDING_JOURNAL_STARTED) }
        persistWarpPending(leaseId, ownerSid, tunnelName)
        runCatching { onStage(WindowsWarpStartupStage.PENDING_JOURNALED) }
    }
    fun markWarpActive(leaseId: UUID)
    fun clearWarp(leaseId: UUID)
    fun recoverWarpTunnel(backend: WindowsWarpTunnelBackend)
    fun beginWarpStartupTrace() = Unit
    fun recordWarpStartupStage(stage: WindowsWarpStartupStage) = Unit
}

internal enum class WindowsWarpStartupStage(val code: String, val responseCode: Int = 0) {
    PLAN_VALIDATION_STARTED("WARP_START_PLAN_VALIDATION_STARTED"),
    PLAN_VALIDATED("WARP_START_PLAN_VALIDATED"),
    PENDING_JOURNAL_STARTED("WARP_START_PENDING_JOURNAL_STARTED"),
    PENDING_JOURNALED("WARP_START_PENDING_JOURNALED"),
    TUNNEL_INSTALL_STARTED("WARP_START_TUNNEL_INSTALL_STARTED"),
    TUNNEL_INSTALLED("WARP_START_TUNNEL_INSTALLED"),
    ROUTE_JOURNAL_STARTED("WARP_START_ROUTE_JOURNAL_STARTED"),
    ROUTE_JOURNALED("WARP_START_ROUTE_JOURNALED"),
    ROUTE_INSTALL_STARTED("WARP_START_ROUTE_INSTALL_STARTED"),
    ROUTE_INSTALLED("WARP_START_ROUTE_INSTALLED"),
    ROUTE_ACTIVATION_JOURNAL_STARTED("WARP_START_ROUTE_ACTIVATION_JOURNAL_STARTED"),
    ROUTE_ACTIVATION_JOURNALED("WARP_START_ROUTE_ACTIVATION_JOURNALED"),
    WARP_ACTIVATION_JOURNAL_STARTED("WARP_START_WARP_ACTIVATION_JOURNAL_STARTED"),
    WARP_ACTIVATION_JOURNALED("WARP_START_WARP_ACTIVATION_JOURNALED"),
    HANDSHAKE_CONFIRMED("WARP_START_HANDSHAKE_CONFIRMED"),
    HANDSHAKE_UNVERIFIED("WARP_START_HANDSHAKE_UNVERIFIED"),
    LEASE_PUBLISH_STARTED("WARP_START_LEASE_PUBLISH_STARTED"),
    LEASE_PUBLISHED("WARP_START_LEASE_PUBLISHED"),
    FAILED_PLAN_VALIDATION("WARP_START_FAILED_PLAN_VALIDATION", 10),
    FAILED_PENDING_JOURNAL("WARP_START_FAILED_PENDING_JOURNAL", 11),
    FAILED_TUNNEL_INSTALL("WARP_START_FAILED_TUNNEL_INSTALL", 12),
    FAILED_ROUTE_JOURNAL("WARP_START_FAILED_ROUTE_JOURNAL", 13),
    FAILED_ROUTE_INSTALL("WARP_START_FAILED_ROUTE_INSTALL", 13),
    FAILED_ROUTE_ACTIVATION_JOURNAL("WARP_START_FAILED_ROUTE_ACTIVATION_JOURNAL", 14),
    FAILED_WARP_ACTIVATION_JOURNAL("WARP_START_FAILED_WARP_ACTIVATION_JOURNAL", 14),
    FAILED_LEASE_PUBLISH("WARP_START_FAILED_LEASE_PUBLISH", 14),
    PENDING_JOURNAL_TARGET_VALIDATED("WARP_START_PENDING_JOURNAL_TARGET_VALIDATED", 15),
    PENDING_JOURNAL_TEMP_CREATED("WARP_START_PENDING_JOURNAL_TEMP_CREATED", 16),
    PENDING_JOURNAL_TEMP_WRITTEN("WARP_START_PENDING_JOURNAL_TEMP_WRITTEN", 17),
    PENDING_JOURNAL_TEMP_VALIDATED("WARP_START_PENDING_JOURNAL_TEMP_VALIDATED", 18),
    PENDING_JOURNAL_TEMP_SIZED("WARP_START_PENDING_JOURNAL_TEMP_SIZED", 19),
    PENDING_JOURNAL_TEMP_WITHIN_PROGRAMDATA("WARP_START_PENDING_JOURNAL_TEMP_WITHIN_PROGRAMDATA", 20),
    PENDING_JOURNAL_TEMP_REPARSE_VALIDATED("WARP_START_PENDING_JOURNAL_TEMP_REPARSE_VALIDATED", 21),
    PENDING_JOURNAL_TEMP_ACL_VIEW_AVAILABLE("WARP_START_PENDING_JOURNAL_TEMP_ACL_VIEW_AVAILABLE", 22),
    PENDING_JOURNAL_TEMP_OWNER_VALIDATED("WARP_START_PENDING_JOURNAL_TEMP_OWNER_VALIDATED", 23),
    PENDING_JOURNAL_TEMP_WRITE_ACL_VALIDATED("WARP_START_PENDING_JOURNAL_TEMP_WRITE_ACL_VALIDATED", 24),
    PENDING_JOURNAL_TEMP_OWNER_ASSIGN_STARTED("WARP_START_PENDING_JOURNAL_TEMP_OWNER_ASSIGN_STARTED", 25),
    PENDING_JOURNAL_TEMP_OWNER_READ("WARP_START_PENDING_JOURNAL_TEMP_OWNER_READ", 26),
    FAILURE_CLEANUP_STARTED("WARP_START_FAILURE_CLEANUP_STARTED"),
    FAILURE_CLEANUP_COMPLETE("WARP_START_FAILURE_CLEANUP_COMPLETE"),
    FAILURE_CLEANUP_INCOMPLETE("WARP_START_FAILURE_CLEANUP_INCOMPLETE"),
}

internal interface WindowsWarpTunnelBackend {
    fun validateAndBuildPlan(configIni: String, tunnelName: String, bypassLan: Boolean, egressOnly: Boolean): RoutePlan
    fun install(configIni: String, tunnelName: String): AutoCloseable
    fun awaitHandshake(tunnelName: String, installedAt: Long): Boolean? = null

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

/** Operations consumed by the broker request loop; kept separate so its transport is fakeable in tests. */
internal interface WindowsNetworkBrokerOperations {
    fun start(caller: WindowsPipeCaller, leaseId: UUID, plan: RoutePlan)
    fun startWarp(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        onStartupStage: (WindowsWarpStartupStage) -> Unit = {},
    ): String
    fun startHev(caller: WindowsPipeCaller, request: WindowsNetworkBrokerProtocol.Request.StartHev)
    fun startPacket(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsPacketTunnelKind) {
        throw UnsupportedOperationException("Windows packet tunnel backend is unavailable")
    }
    fun stopPacket(caller: WindowsPipeCaller, leaseId: UUID) {
        throw UnsupportedOperationException("Windows packet tunnel backend is unavailable")
    }
    fun prepareClassifier(caller: WindowsPipeCaller, leaseId: UUID): Unit =
        throw UnsupportedOperationException("Windows classifier is unavailable")
    fun classifierState(caller: WindowsPipeCaller, leaseId: UUID): WindowsDirectClassifierState =
        throw UnsupportedOperationException("Windows classifier is unavailable")
    fun registerClassifier(caller: WindowsPipeCaller, leaseId: UUID, processId: Int): Unit =
        throw UnsupportedOperationException("Windows classifier is unavailable")
    fun stopClassifier(caller: WindowsPipeCaller, leaseId: UUID): Unit =
        throw UnsupportedOperationException("Windows classifier is unavailable")
    fun attachWarpPolicy(caller: WindowsPipeCaller, leaseId: UUID, attachmentId: UUID, plan: RoutePlan)
    fun detachWarpPolicy(caller: WindowsPipeCaller, leaseId: UUID, attachmentId: UUID)
    fun stop(caller: WindowsPipeCaller, leaseId: UUID)
    fun permitWarpFlow(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        flowId: UUID,
        interfaceName: String,
        interfaceIndex: Int,
        localAddress: String,
        localPort: Int,
        remoteAddress: String,
    )
    fun releaseWarpFlow(caller: WindowsPipeCaller, leaseId: UUID, flowId: UUID)
    fun hevExitCode(caller: WindowsPipeCaller, leaseId: UUID): Int?
    fun verifyLease(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsVerifiedLeaseKind): String =
        throw UnsupportedOperationException("Windows lease verification is unavailable")
    fun releaseAfterPipeDisconnect(caller: WindowsPipeCaller)
}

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
    internal val packetRegistry: WindowsPacketLeaseRegistry? = null,
    internal val classifierRegistry: WindowsDirectClassifierRegistry? = null,
) : WindowsNetworkBrokerOperations {
    private data class FlowLease(val id: UUID, val resource: AutoCloseable)
    private data class Lease(
        val id: UUID,
        val owner: WindowsPipeCaller,
        val plan: RoutePlan,
        var resource: AutoCloseable?,
        val warp: Boolean = false,
        val warpEgressOnly: Boolean = false,
        var networkJournaled: Boolean = true,
        var warpTunnelName: String? = null,
        var policyAttachment: PolicyAttachment? = null,
        val hevProcess: WindowsHevServiceProcess? = null,
        val flows: MutableMap<UUID, FlowLease> = mutableMapOf(),
        var stopping: Boolean = false,
        val ready: Boolean = true,
    ) {
        fun closeResource() {
            resource?.close()
            resource = null
        }

        fun rollbackPolicyAttachment(
            attachmentId: UUID,
            plan: RoutePlan,
            cleanup: AutoCloseable?,
            journaled: Boolean,
            journal: WindowsNetworkLeaseJournal,
            failure: Throwable,
        ) {
            if (cleanup != null) {
                var cleanupClosed = false
                try {
                    cleanup.close()
                    cleanupClosed = true
                    if (journaled) journal.clear(attachmentId)
                } catch (cleanupFailure: Throwable) {
                    failure.addSuppressed(cleanupFailure)
                    policyAttachment = PolicyAttachment(
                        attachmentId,
                        plan,
                        cleanup.takeUnless { cleanupClosed },
                        ready = false,
                    )
                    networkJournaled = journaled
                }
            } else if (journaled) {
                runCatching { journal.clear(attachmentId) }.onFailure { cleanupFailure ->
                    failure.addSuppressed(cleanupFailure)
                    policyAttachment = PolicyAttachment(attachmentId, plan, resource = null, ready = false)
                    networkJournaled = true
                }
            }
        }
    }
    private data class PolicyAttachment(
        val id: UUID,
        val plan: RoutePlan,
        var resource: AutoCloseable?,
        var ready: Boolean = true,
    )
    private data class WarpStartAttempt(
        val caller: WindowsPipeCaller,
        val leaseId: UUID,
        val plan: RoutePlan,
        val tunnelName: String,
        val backend: WindowsWarpTunnelBackend,
        val tunnelJournal: WindowsWarpTunnelJournal,
        var tunnel: AutoCloseable? = null,
        var routes: AutoCloseable? = null,
        var routeJournalWritten: Boolean = false,
        var warpJournalWritten: Boolean = false,
    )

    private var current: Lease? = null
    private var mutationInProgress = false

    @Synchronized
    override fun start(caller: WindowsPipeCaller, leaseId: UUID, plan: RoutePlan) {
        caller.requireInteractiveLocal()
        packetRegistry?.requireCompatibleOwner(caller)
        classifierRegistry?.requireCompatibleOwner(caller)
        require(plan.fwmark == null) { "Windows network service rejects Linux route plans" }
        require(plan.warpTelegramRoutes.isEmpty()) {
            "WARP scoped routes require the typed WARP tunnel service operation"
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
                current = Lease(leaseId, caller, plan, retainedCleanup, ready = false)
                try {
                    checkNotNull(current).closeResource()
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
                    failedStartLease.closeResource()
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
    override fun startWarp(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        configIni: String,
        bypassLan: Boolean,
        egressOnly: Boolean,
        onStartupStage: (WindowsWarpStartupStage) -> Unit,
    ): String {
        caller.requireInteractiveLocal()
        packetRegistry?.requireNoActivePacketTunnel()
        classifierRegistry?.requireNoActiveClassifier()
        require(!egressOnly || !bypassLan) { "WARP egress mode cannot bypass LAN" }
        val backend = checkNotNull(warpBackend) { "Windows WARP service backend is unavailable" }
        val tunnelJournal = checkNotNull(warpJournal) { "Windows WARP service journal is unavailable" }
        check(current == null && !mutationInProgress) { "Another Windows network lease is active" }
        val tunnelName = "ozero" + UUID.randomUUID().toString().replace("-", "").take(9)
        runCatching(tunnelJournal::beginWarpStartupTrace)
        fun report(stage: WindowsWarpStartupStage) {
            runCatching { onStartupStage(stage) }
            runCatching { tunnelJournal.recordWarpStartupStage(stage) }
        }

        report(WindowsWarpStartupStage.PLAN_VALIDATION_STARTED)
        val plan = try {
            backend.validateAndBuildPlan(configIni, tunnelName, bypassLan, egressOnly).also { validatedPlan ->
                require(
                    validatedPlan.interfaceName == tunnelName &&
                        validatedPlan.fwmark == null &&
                        validatedPlan.egressOnly == egressOnly &&
                        validatedPlan.bypassLan == bypassLan,
                ) {
                    "Windows WARP backend returned a plan outside its service-owned tunnel identity"
                }
            }
        } catch (failure: Throwable) {
            report(WindowsWarpStartupStage.FAILED_PLAN_VALIDATION)
            throw failure
        }
        report(WindowsWarpStartupStage.PLAN_VALIDATED)

        mutationInProgress = true
        val attempt = WarpStartAttempt(caller, leaseId, plan, tunnelName, backend, tunnelJournal)
        var failureStage = WindowsWarpStartupStage.FAILED_PENDING_JOURNAL
        try {
            tunnelJournal.persistWarpPending(leaseId, caller.userSid, tunnelName, ::report)
            attempt.warpJournalWritten = true

            failureStage = WindowsWarpStartupStage.FAILED_TUNNEL_INSTALL
            report(WindowsWarpStartupStage.TUNNEL_INSTALL_STARTED)
            val installedAt = System.currentTimeMillis() / 1000
            attempt.tunnel = backend.install(configIni, tunnelName)
            report(WindowsWarpStartupStage.TUNNEL_INSTALLED)
            if (!egressOnly) {
                failureStage = WindowsWarpStartupStage.FAILED_ROUTE_JOURNAL
                report(WindowsWarpStartupStage.ROUTE_JOURNAL_STARTED)
                journal.persistPending(leaseId, caller.userSid, plan)
                attempt.routeJournalWritten = true
                report(WindowsWarpStartupStage.ROUTE_JOURNALED)

                failureStage = WindowsWarpStartupStage.FAILED_ROUTE_INSTALL
                report(WindowsWarpStartupStage.ROUTE_INSTALL_STARTED)
                attempt.routes = configurator.activate(plan)
                report(WindowsWarpStartupStage.ROUTE_INSTALLED)

                failureStage = WindowsWarpStartupStage.FAILED_ROUTE_ACTIVATION_JOURNAL
                report(WindowsWarpStartupStage.ROUTE_ACTIVATION_JOURNAL_STARTED)
                journal.markActive(leaseId)
                report(WindowsWarpStartupStage.ROUTE_ACTIVATION_JOURNALED)
            }

            failureStage = WindowsWarpStartupStage.FAILED_TUNNEL_INSTALL
            backend.awaitHandshake(tunnelName, installedAt)?.let { confirmed ->
                report(
                    if (confirmed) {
                        WindowsWarpStartupStage.HANDSHAKE_CONFIRMED
                    } else {
                        WindowsWarpStartupStage.HANDSHAKE_UNVERIFIED
                    },
                )
            }
            failureStage = WindowsWarpStartupStage.FAILED_WARP_ACTIVATION_JOURNAL
            report(WindowsWarpStartupStage.WARP_ACTIVATION_JOURNAL_STARTED)
            tunnelJournal.markWarpActive(leaseId)
            report(WindowsWarpStartupStage.WARP_ACTIVATION_JOURNALED)

            failureStage = WindowsWarpStartupStage.FAILED_LEASE_PUBLISH
            report(WindowsWarpStartupStage.LEASE_PUBLISH_STARTED)
            val activeTunnel = checkNotNull(attempt.tunnel)
            val activeRoutes = attempt.routes
            val resource = closeInOrder(activeTunnel, activeRoutes)
            current = Lease(
                leaseId, caller, plan, resource,
                warp = true,
                warpEgressOnly = egressOnly,
                networkJournaled = attempt.routeJournalWritten,
                warpTunnelName = tunnelName,
            )
            attempt.tunnel = null
            attempt.routes = null
            report(WindowsWarpStartupStage.LEASE_PUBLISHED)
            return tunnelName
        } catch (failure: Throwable) {
            report(failureStage)
            report(WindowsWarpStartupStage.FAILURE_CLEANUP_STARTED)
            val cleanupComplete = cleanupFailedWarpStart(attempt, failure)
            report(
                if (cleanupComplete) {
                    WindowsWarpStartupStage.FAILURE_CLEANUP_COMPLETE
                } else {
                    WindowsWarpStartupStage.FAILURE_CLEANUP_INCOMPLETE
                },
            )
            throw failure
        } finally {
            mutationInProgress = false
        }
    }

    private fun cleanupFailedWarpStart(attempt: WarpStartAttempt, failure: Throwable): Boolean {
        var cleanupComplete = true
        val routeResource = attempt.routes ?: (failure as? RouteConfigurationException)?.pendingCleanup
        val tunnel = attempt.tunnel
        var tunnelStopped = tunnel == null && !attempt.warpJournalWritten
        var routesClosed = routeResource == null
        if (tunnel != null) {
            runCatching(tunnel::close).onSuccess { tunnelStopped = true }.onFailure {
                cleanupComplete = false
                failure.addSuppressed(it)
            }
        } else if (attempt.warpJournalWritten) {
            runCatching { attempt.backend.recover(attempt.tunnelName) }.onSuccess { tunnelStopped = true }.onFailure {
                cleanupComplete = false
                failure.addSuppressed(it)
            }
        }
        if (routeResource != null && tunnelStopped) {
            runCatching(routeResource::close).onSuccess { routesClosed = true }.onFailure {
                cleanupComplete = false
                failure.addSuppressed(it)
            }
        }
        if (cleanupComplete && attempt.warpJournalWritten) {
            runCatching { attempt.tunnelJournal.clearWarp(attempt.leaseId) }.onFailure {
                cleanupComplete = false
                failure.addSuppressed(it)
            }
        }
        if (cleanupComplete && attempt.routeJournalWritten) {
            runCatching { journal.clear(attempt.leaseId) }.onFailure {
                cleanupComplete = false
                failure.addSuppressed(it)
            }
        }
        if (!cleanupComplete) {
            val retainedTunnel = attempt.tunnel
            current = Lease(
                attempt.leaseId,
                attempt.caller,
                attempt.plan,
                AutoCloseable {
                    if (!tunnelStopped) {
                        if (retainedTunnel != null) {
                            retainedTunnel.close()
                        } else {
                            attempt.backend.recover(attempt.tunnelName)
                        }
                        tunnelStopped = true
                    }
                    if (!routesClosed) {
                        routeResource?.close()
                        routesClosed = true
                    }
                },
                warp = true,
                warpEgressOnly = attempt.plan.egressOnly,
                networkJournaled = attempt.routeJournalWritten,
                warpTunnelName = attempt.tunnelName,
                ready = false,
            )
        }
        return cleanupComplete
    }

    @Synchronized
    override fun attachWarpPolicy(
        caller: WindowsPipeCaller,
        leaseId: UUID,
        attachmentId: UUID,
        plan: RoutePlan,
    ) {
        caller.requireInteractiveLocal()
        val lease = requireOwnedLease(caller, leaseId)
        check(!lease.stopping) { "Windows network lease cleanup is pending" }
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
            lease.rollbackPolicyAttachment(attachmentId, plan, cleanup, journaled, journal, failure)
            throw failure
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    override fun detachWarpPolicy(caller: WindowsPipeCaller, leaseId: UUID, attachmentId: UUID) {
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
    override fun startHev(caller: WindowsPipeCaller, request: WindowsNetworkBrokerProtocol.Request.StartHev) {
        caller.requireInteractiveLocal()
        packetRegistry?.requireCompatibleOwner(caller)
        classifierRegistry?.requireCompatibleOwner(caller)
        check(current == null && !mutationInProgress) { "Another Windows network lease is active" }
        require(request.routePlan.interfaceName == request.interfaceName && request.routePlan.fwmark == null) {
            "HEV route plan must belong to its typed tunnel identity"
        }
        val backend = checkNotNull(hevBackend) { "Windows HEV service backend is unavailable" }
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
                closeInOrder(activeProcess, activeRoutes),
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
                    closeInOrder(retainedProcess, retainedRoutes),
                    hevProcess = retainedProcess,
                    ready = false,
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
    override fun hevExitCode(caller: WindowsPipeCaller, leaseId: UUID): Int? {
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
    override fun verifyLease(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsVerifiedLeaseKind): String {
        caller.requireInteractiveLocal()
        val lease = checkNotNull(current) { "No Windows network lease is active" }
        require(lease.owner == caller && lease.id == leaseId) { "Windows network lease ownership mismatch" }
        check(lease.ready && !lease.stopping && lease.resource != null) { "Windows network lease is not active" }
        return when (kind) {
            WindowsVerifiedLeaseKind.WARP -> {
                val fullTunnel = lease.warp && !lease.warpEgressOnly && lease.networkJournaled
                check(fullTunnel && lease.policyAttachment == null) { "Windows WARP lease is unavailable" }
                checkNotNull(lease.warpTunnelName) { "Windows WARP interface identity is unavailable" }
            }
            WindowsVerifiedLeaseKind.HEV -> {
                check(!lease.warp && lease.hevProcess != null && lease.hevProcess.isAlive() &&
                    lease.hevProcess.exitCodeOrNull() == null
                ) {
                    "Windows HEV lease is unavailable"
                }
                lease.plan.interfaceName
            }
        }
    }

    @Synchronized
    override fun stop(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        val lease = current ?: return // Stop is idempotent after a completed cleanup.
        require(lease.owner == caller) { "Windows network lease belongs to another interactive process" }
        require(lease.id == leaseId) { "Unknown Windows network lease" }
        stopNetworkLease()
    }

    @Synchronized
    override fun startPacket(caller: WindowsPipeCaller, leaseId: UUID, kind: WindowsPacketTunnelKind) {
        caller.requireInteractiveLocal()
        classifierRegistry?.requireNoActiveClassifier()
        check(current == null && !mutationInProgress) { "A Windows network lease is already active" }
        checkNotNull(packetRegistry) { "Windows packet tunnel backend is unavailable" }.start(caller, leaseId, kind)
    }

    @Synchronized
    override fun stopPacket(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        classifierRegistry?.requireNoActiveClassifier()
        check(current == null && !mutationInProgress) { "Stop dependent Windows network routes first" }
        checkNotNull(packetRegistry) { "Windows packet tunnel backend is unavailable" }.stop(caller, leaseId)
    }

    @Synchronized
    override fun prepareClassifier(caller: WindowsPipeCaller, leaseId: UUID) {
        caller.requireInteractiveLocal()
        packetRegistry?.requireCompatibleOwner(caller)
        check(current == null && !mutationInProgress) { "A Windows network lease is already active" }
        checkNotNull(classifierRegistry) { "Windows classifier is unavailable" }.prepare(caller, leaseId)
    }

    override fun classifierState(caller: WindowsPipeCaller, leaseId: UUID): WindowsDirectClassifierState =
        checkNotNull(classifierRegistry) { "Windows classifier is unavailable" }.state(caller, leaseId)

    override fun registerClassifier(caller: WindowsPipeCaller, leaseId: UUID, processId: Int) {
        checkNotNull(classifierRegistry) { "Windows classifier is unavailable" }.register(caller, leaseId, processId.toLong())
    }

    @Synchronized
    override fun stopClassifier(caller: WindowsPipeCaller, leaseId: UUID) {
        check(current == null && !mutationInProgress) { "Stop dependent Windows network routes first" }
        checkNotNull(classifierRegistry) { "Windows classifier is unavailable" }.close(caller, leaseId)
    }

    /** Called before the pipe starts listening; backend recovery restores orphaned routes/WFP/DNS. */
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
            // The journal implementation may clear stale records only after backend recovery succeeds.
            (journal as? WindowsRecoverableNetworkLeaseJournal)?.clearRecovered()
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    internal fun stopNetworkLease() {
        val lease = current ?: return
        check(!mutationInProgress) { "Windows network lease transition is already in progress" }
        mutationInProgress = true
        lease.stopping = true
        try {
            closeFlowLeases(lease)
            lease.closeResource()
            val attachment = lease.policyAttachment
            attachment?.let { clearPolicyAttachment(lease, it) }
            if (lease.networkJournaled && attachment == null) {
                journal.clear(lease.id)
                lease.networkJournaled = false
            }
            if (lease.warp) checkNotNull(warpJournal).clearWarp(lease.id)
            current = null
        } finally {
            mutationInProgress = false
        }
    }

    @Synchronized
    override fun releaseAfterPipeDisconnect(caller: WindowsPipeCaller) {
        packetRegistry?.markDisconnected(caller)
        classifierRegistry?.disconnect(caller)
        val lease = current
        if (lease != null && lease.owner == caller) stopNetworkLease()
        if (current == null) packetRegistry?.retryDisconnected()
    }

    /** Retries a disconnect cleanup before the pipe accepts a new process identity. */
    @Synchronized
    fun retryDisconnectedOwnerCleanup() {
        classifierRegistry?.retryRetired()
        if (current == null) {
            if (warpJournal != null && warpBackend != null) warpJournal.recoverWarpTunnel(warpBackend)
        } else {
            stopNetworkLease()
        }
        packetRegistry?.retryDisconnected()
    }

    @Synchronized
    override fun permitWarpFlow(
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
        check(!lease.stopping) { "Windows network lease cleanup is pending" }
        val attachment = lease.policyAttachment
        check(attachment == null || attachment.ready) { "WARP policy attachment cleanup is pending" }
        val policyPlan = attachment?.plan ?: lease.plan
        require(policyPlan.warpTelegramRoutes.any { it.interfaceName == interfaceName }) {
            "WARP flow interface is outside the active route lease"
        }
        require(interfaceIndex > 0 && localPort in 1..65_535) { "Invalid WARP flow socket identity" }
        val local = RouteInputs.ip(localAddress)
        val remote = RouteInputs.ip(remoteAddress)
        require(local.family == 4 && remote.family == 4) { "WARP scoped flow must use IPv4" }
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
    override fun releaseWarpFlow(caller: WindowsPipeCaller, leaseId: UUID, flowId: UUID) {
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
}

internal fun WindowsNetworkLeaseService.stopForServiceShutdown() = synchronized(this) {
    classifierRegistry?.shutdown()
    stopNetworkLease()
    packetRegistry?.shutdown()
}

internal fun WindowsNetworkLeaseService.recoverBeforeAcceptingClients(recover: () -> Unit) {
    recoverBeforeAcceptingClients(recoverHevProcesses = {}, recoverWarpTunnel = {}, recoverNetworkState = recover)
}

internal fun WindowsNetworkLeaseService.recoverBeforeAcceptingClients(
    recoverWarpTunnel: () -> Unit,
    recoverNetworkState: () -> Unit,
) {
    recoverBeforeAcceptingClients(
        recoverHevProcesses = {}, recoverWarpTunnel = recoverWarpTunnel, recoverNetworkState = recoverNetworkState,
    )
}

/** Retain the next cleanup step when an earlier resource has already been released. */
private fun closeInOrder(vararg resources: AutoCloseable?): AutoCloseable {
    val pending = resources.filterNotNull()
    var next = 0
    return AutoCloseable {
        while (next < pending.size) {
            pending[next].close()
            next++
        }
    }
}

internal interface WindowsRecoverableNetworkLeaseJournal : WindowsNetworkLeaseJournal {
    fun clearRecovered()
}
