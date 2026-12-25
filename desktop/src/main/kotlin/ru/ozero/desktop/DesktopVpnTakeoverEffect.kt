package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runInterruptible
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime.PolicySession
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker

internal fun DesktopAppState.verifiedConnectionOwner(): String? = when {
    proxyConnectionSnapshot.state == DesktopVpnController.State.VERIFIED &&
        !proxyConnectionSnapshot.operationPending -> "policy:${proxyConnectionSnapshot.engineId}"
    connectionSnapshot.state == DesktopVpnController.State.VERIFIED &&
        !connectionSnapshot.operationPending -> "singbox"
    warpConnectionSnapshot.state == DesktopWarpConnection.State.VERIFIED &&
        !warpConnectionSnapshot.operationPending -> "warp"
    fptnSnapshot.state == DesktopVpnController.State.VERIFIED && !fptnSnapshot.operationPending -> "fptn"
    byeDpiState == DesktopVpnController.State.VERIFIED && !byeDpiOperationPending -> "byedpi"
    urNetworkSnapshot.state == UrnetworkDesktopConnection.State.VERIFIED -> "urnetwork"
    else -> null
}

internal fun policyTakeoverOwner(
    snapshot: DesktopProxyConnection.Snapshot,
    session: PolicySession?,
    verifiedSession: PolicySession?,
    baseline: DesktopTakeoverBaseline? = null,
): String? {
    if (session == null || snapshot.engineId != session.engineId) return null
    if (snapshot.operationPending || snapshot.disconnecting) return null
    val verified = snapshot.state == DesktopVpnController.State.VERIFIED
    val retained = snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED && session === verifiedSession
    val baselineMatches = baseline?.session === session && baseline?.owner == "policy:${session.engineId}"
    val started = snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED && baselineMatches
    return if (verified || retained || started) "policy:${session.engineId}" else null
}

internal class DesktopTakeoverBaseline(
    val owner: String,
    val session: PolicySession?,
    val routes: Set<DesktopVpnRouteOwner>,
    val warpGeneration: Long? = null,
)

internal fun standaloneWarpTakeoverOwner(
    snapshot: DesktopWarpConnection.Snapshot,
    generation: Long?,
    baseline: DesktopTakeoverBaseline?,
): String? {
    if (baseline?.owner != "warp" || baseline.session != null || generation == null) return null
    if (baseline.warpGeneration != generation || !snapshot.sessionPresent || snapshot.operationPending) return null
    return "warp".takeIf {
        snapshot.state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED ||
            snapshot.state == DesktopWarpConnection.State.VERIFIED
    }
}

internal fun isCurrentTakeoverGeneration(
    expected: DesktopTakeoverBaseline?,
    current: DesktopTakeoverBaseline?,
): Boolean = expected === current

internal fun takeoverOwner(
    verifiedOwner: String?,
    policyOwner: String?,
): String? = if (verifiedOwner == null || verifiedOwner.startsWith("policy:")) policyOwner else verifiedOwner

/** Recheck identity after reading the snapshot because the session can change during that read. */
internal fun isCurrentTakeoverOwner(
    owner: String,
    session: PolicySession?,
    verified: String?,
    currentSession: () -> PolicySession?,
    snapshot: () -> DesktopProxyConnection.Snapshot,
    verifiedSession: PolicySession? = null,
    baseline: DesktopTakeoverBaseline? = null,
): Boolean {
    if (session == null) return verified == owner
    if (verified != null && verified != owner) return false
    val current = currentSession()
    if (current !== session) return false
    return policyTakeoverOwner(snapshot(), current, verifiedSession, baseline) == owner && currentSession() === session
}

@Composable
internal fun DesktopAppState.DesktopVpnTakeoverEffect() {
    val verifiedOwner = verifiedConnectionOwner()
    val session = policyRuntime.currentPolicySession
    val policySnapshot = policyRuntime.snapshot()
    val stableSession = session?.takeIf { it === policyRuntime.currentPolicySession }
    var verifiedSession by remember { mutableStateOf<PolicySession?>(null) }
    val baseline by takeoverBaseline.collectAsState()
    val policyOwner = policyTakeoverOwner(policySnapshot, stableSession, verifiedSession, baseline)
    SideEffect {
        verifiedSession = stableSession.takeIf {
            policyOwner != null &&
                (policySnapshot.state == DesktopVpnController.State.VERIFIED || it === verifiedSession)
        }
    }
    val windows = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
    val warpGeneration = if (windows) warpConnection.activeNetworkGuardGeneration() else null
    val standaloneWarpOwner = if (windows) {
        standaloneWarpTakeoverOwner(warpConnectionSnapshot, warpGeneration, baseline)
    } else {
        null
    }
    val owner = takeoverOwner(verifiedOwner ?: standaloneWarpOwner.takeIf { policyOwner == null }, policyOwner)
    val ownerSession = stableSession.takeIf { policyOwner != null && owner == policyOwner }
    val currentOwner by rememberUpdatedState(owner)
    LaunchedEffect(owner, ownerSession, baseline, warpGeneration) {
        if (owner == null) return@LaunchedEffect
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { runInterruptible(Dispatchers.IO) { DesktopVpnRoutes.snapshot() } },
            pause = { delay(2_000) },
            isCurrentOwner = {
                currentOwner == owner &&
                    isCurrentTakeoverGeneration(baseline, takeoverBaseline.value) &&
                    isCurrentTakeoverOwner(owner, ownerSession, verifiedSession, baseline, warpGeneration)
            },
            onTakeover = { yieldToExternalVpn(owner, ownerSession, baseline, warpGeneration) },
            baseline = baseline?.takeIf { it.owner == owner && it.session === ownerSession }?.routes,
        )
        monitor.onNetworkChange()
        DesktopVpnNetworkChanges.events().collect {
            monitor.onNetworkChange()
        }
    }
}

/** Confirms a route change before yielding the still-current connection once. */
internal class DesktopVpnTakeoverMonitor(
    private val snapshot: suspend () -> Set<DesktopVpnRouteOwner>?,
    private val pause: suspend () -> Unit,
    private val isCurrentOwner: () -> Boolean,
    private val onTakeover: () -> Unit,
    baseline: Set<DesktopVpnRouteOwner>? = null,
) {
    private val detector = DesktopVpnTakeoverDetector(baseline)
    private var yielded = false

    suspend fun onNetworkChange() {
        if (yielded) return
        var takeover = detector.observe(snapshot())
        var remainingConfirmations = 2
        while (takeover == null && detector.needsConfirmation && remainingConfirmations > 0) {
            remainingConfirmations--
            pause()
            takeover = detector.observe(snapshot())
        }
        if (takeover != null && isCurrentOwner()) {
            yielded = true
            onTakeover()
        }
    }
}

private fun DesktopAppState.isCurrentTakeoverOwner(
    owner: String,
    session: PolicySession?,
    verifiedSession: PolicySession?,
    baseline: DesktopTakeoverBaseline?,
    warpGeneration: Long?,
): Boolean {
    if (owner == "warp" && System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
        val currentGeneration = warpConnection.activeNetworkGuardGeneration()
        if (warpGeneration == null || policyRuntime.currentPolicySession != null) return false
        if (standaloneWarpTakeoverOwner(warpConnection.snapshot(), currentGeneration, baseline) != owner) return false
        return warpConnection.activeNetworkGuardGeneration() == warpGeneration
    }
    val verified = verifiedConnectionOwner()
    return isCurrentTakeoverOwner(
        owner, session, verified,
        currentSession = { policyRuntime.currentPolicySession },
        snapshot = { policyRuntime.snapshot() },
        verifiedSession = verifiedSession,
        baseline = baseline,
    )
}

private fun DesktopAppState.yieldToExternalVpn(
    owner: String,
    session: PolicySession?,
    baseline: DesktopTakeoverBaseline?,
    warpGeneration: Long?,
) {
    dispatchExternalVpnTakeover(
        owner = owner,
        session = session,
        isLinux = System.getProperty("os.name").startsWith("Linux", ignoreCase = true),
        isCurrentGeneration = { isCurrentTakeoverGeneration(baseline, takeoverBaseline.value) },
        markYield = { LinuxHelperSessionBroker.markYieldForActiveLeases() },
        disconnectPolicy = { policySession, prepare -> disconnectPolicyForTakeover(policySession, prepare) },
        disconnectSingbox = { connection.disconnect() },
        disconnectOther = {
            if (owner == "warp" && System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
                if (warpGeneration != null && policyRuntime.currentPolicySession == null) {
                    warpConnection.disconnectActiveNetworkGeneration(warpGeneration) {
                        isCurrentTakeoverGeneration(baseline, takeoverBaseline.value)
                    }
                }
            } else {
                disconnectHomeOther()
            }
        },
    )
}

internal fun dispatchExternalVpnTakeover(
    owner: String,
    session: PolicySession?,
    isLinux: Boolean,
    isCurrentGeneration: () -> Boolean,
    markYield: () -> Unit,
    disconnectPolicy: (PolicySession, () -> Boolean) -> Unit,
    disconnectSingbox: () -> Unit,
    disconnectOther: () -> Unit,
) {
    when {
        session != null -> {
            disconnectPolicy(session) prepare@{
                if (!isCurrentGeneration()) return@prepare false
                if (isLinux) markYield()
                true
            }
        }
        else -> {
            if (!isCurrentGeneration()) return
            if (isLinux) markYield()
            if (owner == "singbox") disconnectSingbox() else disconnectOther()
        }
    }
}
