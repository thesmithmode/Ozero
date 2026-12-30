package ru.ozero.desktop.engines.warp

import java.util.concurrent.ScheduledExecutorService
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupAttemptResult
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.StartupOutcome
import ru.ozero.desktop.engines.warp.DesktopWarpConnection.State

internal class DesktopWarpSessionState {
    @Volatile
    var state = State.STOPPED

    @Volatile
    var session: AutoCloseable? = null

    @Volatile
    var diagnosticFailure: Throwable? = null

    @Volatile
    var errorMessage: String? = null

    @Volatile
    var activeProfileName: String? = null

    @Volatile
    var peerHandshakeConfirmed = false

    @Volatile
    var activeEgressTarget: DesktopWarpEgressTarget? = null
    var activeProbeDnsServers: List<String> = emptyList()
}

internal class DesktopWarpStartupPublisher(
    private val lock: Any,
    private val sessionState: DesktopWarpSessionState,
    private val routedSocksLease: DesktopWarpRoutedSocksLease,
    private val trafficMonitor: DesktopWarpTrafficMonitor,
    private val trafficExecutor: ScheduledExecutorService,
    private val generation: () -> Long,
    val ownsConnect: (Long) -> Boolean,
    private val onSessionExit: (Long, Int?, Throwable?) -> Unit,
) {
    fun handleConnectFailure(
        sessionGeneration: Long,
        failure: Throwable,
        previous: StartupAttemptResult,
    ): StartupAttemptResult {
        val uncommittedSession = synchronized(lock) {
            if (!ownsConnect(sessionGeneration)) {
                null
            } else {
                sessionState.session.also { sessionState.session = null }
            }
        }
        val cleaned = uncommittedSession != null && runCatching { uncommittedSession.close() }.isSuccess
        return synchronized(lock) {
            if (ownsConnect(sessionGeneration)) {
                sessionState.diagnosticFailure = failure
                routedSocksLease.allowed = false
                sessionState.peerHandshakeConfirmed = false
                sessionState.activeEgressTarget = null
                trafficMonitor.clear()
                if (cleaned || uncommittedSession == null) {
                    sessionState.activeProfileName = null
                    sessionState.errorMessage = safeWarpError(failure)
                    sessionState.state = State.STOPPED
                    return@synchronized StartupAttemptResult.FailedCleanupComplete
                } else {
                    sessionState.session = uncommittedSession
                    sessionState.errorMessage = safeWarpStopError()
                    sessionState.state = State.FAILED
                    return@synchronized StartupAttemptResult.FailedCleanupLeasePending
                }
            } else {
                previous
            }
        }
    }

    fun cancelPublication(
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
                routedSocksLease.allowed = false
                sessionState.peerHandshakeConfirmed = false
                sessionState.activeEgressTarget = null
                trafficMonitor.clear()
                if (cleanupFailure == null) {
                    sessionState.session = null
                    sessionState.activeProfileName = null
                    sessionState.errorMessage = null
                    sessionState.diagnosticFailure = null
                    sessionState.state = State.STOPPED
                    result = StartupAttemptResult.Cancelled
                } else {
                    sessionState.session = cleanup
                    sessionState.errorMessage = safeWarpStopError()
                    sessionState.diagnosticFailure = cleanupFailure
                    sessionState.state = State.FAILED
                    result = StartupAttemptResult.FailedCleanupLeasePending
                }
            }
        }
        return result
    }

    fun publishStartup(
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
        sessionState.session = outcome.session
        sessionState.activeProbeDnsServers = outcome.dnsServers.toList()
        routedSocksLease.allowed = outcome.routedSocksAllowed
        routedSocksLease.ipv4Only = outcome.routedSocksIpv4Only
        sessionState.peerHandshakeConfirmed = outcome.peerHandshakeConfirmed
        if (egressOnly) {
            sessionState.activeEgressTarget = DesktopWarpSessionStartup.egressTarget(outcome, profile, ipv6Enabled)
        }
        sessionState.state = State.ACTIVE_UNVERIFIED
        DesktopWarpSessionStartup.observeExit(sessionGeneration, outcome, trafficExecutor, onSessionExit)
        if (sessionState.state.isActive()) outcome.interfaceName?.let { trafficMonitor.start(it, generation()) }
        if (!sessionState.state.isActive() || (egressOnly && sessionState.activeEgressTarget == null)) {
            StartupAttemptResult.FailedCleanupLeasePending
        } else {
            StartupAttemptResult.Active
        }
    }

    private fun publishFailed(
        sessionGeneration: Long,
        outcome: StartupOutcome.Failed,
        previous: StartupAttemptResult,
    ): StartupAttemptResult = synchronized(lock) {
        if (!ownsConnect(sessionGeneration)) return@synchronized previous
        routedSocksLease.allowed = false
        sessionState.peerHandshakeConfirmed = false
        sessionState.activeEgressTarget = null
        if (outcome.pendingCleanup != null) {
            sessionState.session = outcome.pendingCleanup
            sessionState.errorMessage = safeWarpStopError()
        } else {
            sessionState.activeProfileName = null
            sessionState.errorMessage = safeWarpError(outcome.failure)
        }
        sessionState.diagnosticFailure = outcome.failure
        sessionState.state = State.FAILED
        if (outcome.pendingCleanup == null) {
            StartupAttemptResult.FailedCleanupComplete
        } else {
            StartupAttemptResult.FailedCleanupLeasePending
        }
    }

    private fun State.isActive(): Boolean = this == State.ACTIVE_UNVERIFIED || this == State.VERIFIED
}
