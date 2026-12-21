package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker

private fun DesktopAppState.verifiedConnectionOwner(): String? = when {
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

@Composable
internal fun DesktopAppState.DesktopVpnTakeoverEffect() {
    val owner = verifiedConnectionOwner()
    val currentOwner by rememberUpdatedState(owner)
    LaunchedEffect(owner) {
        if (owner == null) return@LaunchedEffect
        val detector = DesktopVpnTakeoverDetector()
        while (true) {
            val snapshot = withContext(Dispatchers.IO) { DesktopVpnRoutes.snapshot() }
            val takeover = detector.observe(snapshot)
            if (takeover != null && currentOwner == owner && verifiedConnectionOwner() == owner) {
                yieldToExternalVpn(owner)
                return@LaunchedEffect
            }
            delay(10_000)
        }
    }
}

private fun DesktopAppState.yieldToExternalVpn(owner: String) {
    if (System.getProperty("os.name").startsWith("Linux", ignoreCase = true)) {
        LinuxHelperSessionBroker.markYieldForActiveLeases()
    }
    when (owner) {
        "singbox" -> connection.disconnect()
        else -> disconnectHomeOther()
    }
}
