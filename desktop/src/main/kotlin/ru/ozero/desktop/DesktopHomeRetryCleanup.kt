package ru.ozero.desktop

import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun DesktopAppState.homeRetryCleanupComplete(): Boolean {
    if (manualProxyOwner.snapshot().state != DesktopVpnController.State.STOPPED) return false
    if (urNetworkSnapshot.state != UrnetworkDesktopConnection.State.FAILED) return homeFailureCleanupComplete
    // A failed URnetwork startup can release its last target after the attempt result has been
    // published. The next selection may proceed only after both the target and policy are free.
    val policy = proxyConnectionSnapshot
    val policyReleased = policy.homeRetryPolicyReleased()
    val noPendingOperation = homeRetryHasNoPendingOperation(policy.disconnecting)
    val othersStopped = homeRetryOtherSessionsStopped()
    val cancelledAndIdle = homeCancelledAttempt && noPendingOperation && othersStopped
    if (cancelledAndIdle && cancelledUrnetworkOwnersStopped()) return true
    if (!policyReleased || !noPendingOperation || !othersStopped) return false
    return (homeFailureCleanupComplete || homeDismissedFailure) &&
        !urNetworkSnapshot.cleanupPending &&
        !urNetworkConnection.snapshot().cleanupPending
}

private fun DesktopProxyConnection.Snapshot.homeRetryPolicyReleased(): Boolean =
    state == DesktopVpnController.State.STOPPED &&
        !operationPending &&
        engineId == null &&
        reservedEngineIds.isEmpty()

private fun DesktopAppState.homeRetryHasNoPendingOperation(policyDisconnecting: Boolean): Boolean =
    !connectionSnapshot.operationPending &&
        !fptnSnapshot.operationPending &&
        !byeDpiOperationPending &&
        !policyDisconnecting

private fun DesktopAppState.homeRetryOtherSessionsStopped(): Boolean =
    manualProxyOwner.snapshot().state == DesktopVpnController.State.STOPPED &&
        connectionSnapshot.state == DesktopVpnController.State.STOPPED &&
        fptnSnapshot.state == DesktopVpnController.State.STOPPED &&
        byeDpiState == DesktopVpnController.State.STOPPED &&
        !warpSessionBusy

private fun DesktopAppState.cancelledUrnetworkOwnersStopped(): Boolean {
    val policy = policyRuntime.snapshot()
    val urnetwork = urNetworkConnection.snapshot()
    val policyIdle = !policy.operationPending && !policy.disconnecting
    val policyReleased = policy.engineId == null && policy.reservedEngineIds.isEmpty()
    val policyStopped = policy.state == DesktopVpnController.State.STOPPED && policyIdle && policyReleased
    val urnetworkStopped = urnetwork.state == UrnetworkDesktopConnection.State.STOPPED && !urnetwork.cleanupPending
    return policyStopped && urnetworkStopped
}
