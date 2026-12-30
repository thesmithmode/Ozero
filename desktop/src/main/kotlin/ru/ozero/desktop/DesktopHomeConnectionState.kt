package ru.ozero.desktop

import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.singbox.PolicyNetworkRecovery
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.LinuxPolicyProbeResult

internal enum class DesktopPowerDiscState { Off, Connecting, Connected }

internal enum class DesktopHomeAccess {
    Standard,
    Local,
    Checking,
    Recovering,
    RecoveryExhausted,
    Confirmed,
    Unconfirmed,
    Failed,
}

internal fun desktopHomeAccess(
    proxy: DesktopProxyConnection.Snapshot,
    byeDpi: DesktopVpnController.State,
    checkPolicy: Boolean,
    result: LinuxPolicyProbeResult?,
    connecting: Boolean = false,
): DesktopHomeAccess = when {
    checkPolicy && proxy.state == DesktopVpnController.State.FAILED -> DesktopHomeAccess.Failed
    proxy.state == DesktopVpnController.State.STOPPED && byeDpi == DesktopVpnController.State.VERIFIED ->
        DesktopHomeAccess.Local
    proxy.state == DesktopVpnController.State.STOPPED &&
        byeDpi == DesktopVpnController.State.ACTIVE_UNVERIFIED &&
        !connecting -> DesktopHomeAccess.Unconfirmed
    proxy.state == DesktopVpnController.State.ACTIVE_UNVERIFIED && result != null -> DesktopHomeAccess.Unconfirmed
    !checkPolicy -> DesktopHomeAccess.Standard
    proxy.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> DesktopHomeAccess.Checking
    proxy.state != DesktopVpnController.State.VERIFIED -> DesktopHomeAccess.Standard
    result is LinuxPolicyProbeResult.Verified -> DesktopHomeAccess.Confirmed
    else -> DesktopHomeAccess.Unconfirmed
}

/** A standalone WARP session has no policy probe; ownership alone is not internet proof. */
internal fun DesktopAppState.homeAccess(
    result: LinuxPolicyProbeResult?,
    baseline: DesktopTakeoverBaseline?,
): DesktopHomeAccess {
    val proxy = proxyConnectionSnapshot
    val access = desktopHomeAccess(proxy, byeDpiState, policyProbe != null, result, connecting = autoConnectPending)
    if (!autoConnectPending) {
        desktopPolicyRecoveryAccess(proxy, policyRuntime.currentPolicySession, result)?.let { return it }
    }
    if (access != DesktopHomeAccess.Standard || autoConnectPending) return access
    if (proxy.state != DesktopVpnController.State.STOPPED || proxy.operationPending || proxy.disconnecting) {
        return access
    }
    if (connectionSnapshot.state != DesktopVpnController.State.STOPPED) return access
    if (policyRuntime.currentPolicySession != null || homeOtherSession().label != "WARP") return access
    if (warpConnectionSnapshot.state != DesktopWarpConnection.State.ACTIVE_UNVERIFIED) return access
    val owner = standaloneWarpTakeoverOwner(
        warpConnectionSnapshot,
        warpConnection.activeNetworkGuardGeneration(),
        baseline,
    )
    return if (owner == "warp") DesktopHomeAccess.Unconfirmed else access
}

/** The recovery label belongs only to the current active policy and its current evidence. */
internal fun desktopPolicyRecoveryAccess(
    proxy: DesktopProxyConnection.Snapshot,
    session: PolicySession?,
    result: LinuxPolicyProbeResult?,
): DesktopHomeAccess? {
    if (session == null || proxy.state != DesktopVpnController.State.ACTIVE_UNVERIFIED) return null
    if (proxy.operationPending || proxy.disconnecting) return null
    if (proxy.engineId?.let { homePolicyEngineMatches(session.engineId, it) } != true) return null
    if (session.probeResult !== result) return null
    return when (session.networkRecovery) {
        PolicyNetworkRecovery.RECOVERING -> DesktopHomeAccess.Recovering
        PolicyNetworkRecovery.EXHAUSTED -> DesktopHomeAccess.RecoveryExhausted
        PolicyNetworkRecovery.NONE -> null
    }
}

internal fun DesktopHomeAccess.powerState(default: DesktopPowerDiscState): DesktopPowerDiscState = when (this) {
    DesktopHomeAccess.Failed, DesktopHomeAccess.RecoveryExhausted -> DesktopPowerDiscState.Off
    DesktopHomeAccess.Checking, DesktopHomeAccess.Recovering -> DesktopPowerDiscState.Connecting
    DesktopHomeAccess.Unconfirmed, DesktopHomeAccess.Local ->
        if (default == DesktopPowerDiscState.Off) default else DesktopPowerDiscState.Connecting
    else -> default
}

internal fun desktopHomeBackdropState(
    singbox: SingboxDesktopConnection.Snapshot,
    warp: DesktopWarpConnection.Snapshot,
    proxy: DesktopProxyConnection.Snapshot,
    byeDpi: DesktopVpnController.State,
    access: DesktopHomeAccess = DesktopHomeAccess.Standard,
): OzeroDesktopBackdropState {
    when (access) {
        DesktopHomeAccess.RecoveryExhausted, DesktopHomeAccess.Failed -> return OzeroDesktopBackdropState.Off
        DesktopHomeAccess.Checking, DesktopHomeAccess.Recovering, DesktopHomeAccess.Local,
        DesktopHomeAccess.Unconfirmed -> return OzeroDesktopBackdropState.Connecting
        DesktopHomeAccess.Standard, DesktopHomeAccess.Confirmed -> Unit
    }
    return when {
        warp.state == DesktopWarpConnection.State.VERIFIED && !proxy.isStoppingPolicyFor("WARP") ->
            OzeroDesktopBackdropState.Connected
        proxy.state == DesktopVpnController.State.VERIFIED && !proxy.disconnecting ->
            OzeroDesktopBackdropState.Connected
        singbox.showsVerifiedOnHome(proxy) -> OzeroDesktopBackdropState.Connected
        proxy.disconnecting || proxy.state == DesktopVpnController.State.STOPPING || singbox.disconnecting ->
            OzeroDesktopBackdropState.Off
        homeIsConnecting(byeDpi, warp, proxy, singbox) -> OzeroDesktopBackdropState.Connecting
        else -> OzeroDesktopBackdropState.Off
    }
}

private fun homeIsConnecting(
    byeDpi: DesktopVpnController.State,
    warp: DesktopWarpConnection.Snapshot,
    proxy: DesktopProxyConnection.Snapshot,
    singbox: SingboxDesktopConnection.Snapshot,
): Boolean =
    byeDpi.isConnectingState() ||
        byeDpi.isUnverifiedState() ||
        warp.state.toVpnControllerState().isConnectingState() ||
        warp.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
        proxy.state.isConnectingState() ||
        proxy.state.isUnverifiedState() ||
        proxy.operationPending ||
        singbox.state.isConnectingState() ||
        singbox.state.isUnverifiedState() ||
        singbox.operationPending ||
        warp.operationPending

internal fun DesktopVpnController.State.toDesktopPowerDiscState(
    operationPending: Boolean = false,
    disconnecting: Boolean = false,
): DesktopPowerDiscState = when {
    disconnecting || this == DesktopVpnController.State.STOPPING -> DesktopPowerDiscState.Off
    this == DesktopVpnController.State.VERIFIED -> DesktopPowerDiscState.Connected
    operationPending || isConnectingState() -> DesktopPowerDiscState.Connecting
    isUnverifiedState() -> DesktopPowerDiscState.Connecting
    else -> DesktopPowerDiscState.Off
}

private fun DesktopVpnController.State.isConnectingState(): Boolean =
    this == DesktopVpnController.State.STARTING || this == DesktopVpnController.State.STOPPING

private fun DesktopVpnController.State.isUnverifiedState(): Boolean =
    this == DesktopVpnController.State.ACTIVE_UNVERIFIED

internal fun UrnetworkDesktopConnection.State.toVpnControllerState(): DesktopVpnController.State = when (this) {
    UrnetworkDesktopConnection.State.STOPPED -> DesktopVpnController.State.STOPPED
    UrnetworkDesktopConnection.State.STARTING -> DesktopVpnController.State.STARTING
    UrnetworkDesktopConnection.State.CONNECTED -> DesktopVpnController.State.ACTIVE_UNVERIFIED
    UrnetworkDesktopConnection.State.VERIFIED -> DesktopVpnController.State.VERIFIED
    UrnetworkDesktopConnection.State.STOPPING -> DesktopVpnController.State.STOPPING
    UrnetworkDesktopConnection.State.FAILED -> DesktopVpnController.State.FAILED
}

internal fun DesktopWarpConnection.State.toVpnControllerState(): DesktopVpnController.State = when (this) {
    DesktopWarpConnection.State.STOPPED -> DesktopVpnController.State.STOPPED
    DesktopWarpConnection.State.STARTING -> DesktopVpnController.State.STARTING
    DesktopWarpConnection.State.ACTIVE_UNVERIFIED -> DesktopVpnController.State.ACTIVE_UNVERIFIED
    DesktopWarpConnection.State.VERIFIED -> DesktopVpnController.State.VERIFIED
    DesktopWarpConnection.State.STOPPING -> DesktopVpnController.State.STOPPING
    DesktopWarpConnection.State.FAILED -> DesktopVpnController.State.FAILED
}

internal fun SingboxDesktopConnection.Snapshot.powerDiscState(): DesktopPowerDiscState =
    state.toDesktopPowerDiscState(operationPending = operationPending, disconnecting = disconnecting)

internal fun connectionStatusText(snapshot: SingboxDesktopConnection.Snapshot): String = when {
    snapshot.disconnecting -> "Отключение…"
    snapshot.operationPending -> "Подключение…"
    snapshot.state == DesktopVpnController.State.STOPPED -> "Отключено"
    snapshot.state == DesktopVpnController.State.STARTING -> "Подключение…"
    snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Подключение…"
    snapshot.state == DesktopVpnController.State.VERIFIED -> "Подключено"
    snapshot.state == DesktopVpnController.State.STOPPING -> "Отключение…"
    snapshot.state == DesktopVpnController.State.FAILED -> "Ошибка"
    else -> "Отключено"
}

internal fun desktopHomeIpMetadata(
    access: DesktopHomeAccess,
    engineId: String?,
    result: LinuxPolicyProbeResult?,
    legacy: DesktopConnectionIpMetadata?,
    session: PolicySession? = null,
): DesktopConnectionIpMetadata? {
    if (engineId == null || session == null) return null
    return when (access) {
        DesktopHomeAccess.Checking -> if (homePolicyEngineMatches(session.engineId, engineId)) {
            DesktopConnectionIpMetadata(engineId, null, loading = true, session = session)
        } else {
            null
        }
        DesktopHomeAccess.Confirmed -> confirmedHomeIpMetadata(engineId, result, legacy, session)
        else -> null
    }
}

private fun confirmedHomeIpMetadata(
    engineId: String,
    result: LinuxPolicyProbeResult?,
    legacy: DesktopConnectionIpMetadata?,
    session: PolicySession,
): DesktopConnectionIpMetadata? = when {
    legacy != null &&
        legacy.session === session &&
        (!session.proof.hasReaders() || legacy.matchesProof(session, result)) &&
        homePolicyEngineMatches(legacy.engineId, engineId) -> legacy
    homePolicyEngineMatches(session.engineId, engineId) &&
        result is LinuxPolicyProbeResult.Verified &&
        (!session.proof.hasReaders() || session.probeResult === result) ->
        DesktopConnectionIpMetadata(
            engineId,
            result.info,
            session = session,
        )
    else -> null
}

private fun DesktopConnectionIpMetadata.matchesProof(session: PolicySession, result: LinuxPolicyProbeResult?): Boolean =
    proofGeneration == session.evidence.generation && session.probeResult === result

private fun SingboxDesktopConnection.Snapshot.showsVerifiedOnHome(proxy: DesktopProxyConnection.Snapshot): Boolean =
    state == DesktopVpnController.State.VERIFIED && !disconnecting && !proxy.isStoppingPolicyFor("SINGBOX")

internal fun DesktopProxyConnection.Snapshot.isStoppingPolicyFor(label: String): Boolean =
    (disconnecting || state == DesktopVpnController.State.STOPPING) &&
        engineId?.let { homePolicyEngineMatches(it, label) } == true

private fun homePolicyEngineMatches(policyEngineId: String, homeEngineId: String): Boolean {
    val chained = policyEngineId.equals("byedpi-singbox", ignoreCase = true)
    return policyEngineId.equals(homeEngineId, ignoreCase = true) || (chained && homeEngineId.equals("SINGBOX", true))
}

internal fun DesktopAppState.homeShowsCancel(access: DesktopHomeAccess): Boolean {
    return autoConnectPending ||
        manualProxySnapshot.state == DesktopVpnController.State.STARTING ||
        access == DesktopHomeAccess.Checking ||
        warpRegistrationInProgress ||
        (
            proxyConnectionSnapshot.operationPending &&
                !proxyConnectionSnapshot.disconnecting
            ) ||
        (connectionSnapshot.operationPending && !connectionSnapshot.disconnecting) ||
        (
            warpConnectionSnapshot.operationPending &&
                warpConnectionSnapshot.state == DesktopWarpConnection.State.STARTING
            ) ||
        (
            fptnSnapshot.operationPending &&
                fptnSnapshot.state == DesktopVpnController.State.STARTING
            ) ||
        (byeDpiOperationPending && byeDpiState == DesktopVpnController.State.STARTING) ||
        urNetworkSnapshot.state == UrnetworkDesktopConnection.State.STARTING
}
