package ru.ozero.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runInterruptible
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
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

@Composable
internal fun DesktopAppState.DesktopVpnTakeoverEffect() {
    val owner = verifiedConnectionOwner()
    val currentOwner by rememberUpdatedState(owner)
    LaunchedEffect(owner) {
        if (owner == null) return@LaunchedEffect
        val detector = DesktopVpnTakeoverDetector()
        var yielded = false
        DesktopVpnNetworkChanges.events().collect {
            if (yielded) return@collect
            val snapshot = runInterruptible(Dispatchers.IO) { DesktopVpnRoutes.snapshot() }
            var takeover = detector.observe(snapshot)
            var remainingConfirmations = 2
            while (takeover == null && detector.needsConfirmation && remainingConfirmations > 0) {
                remainingConfirmations--
                delay(2_000)
                val confirmation = runInterruptible(Dispatchers.IO) { DesktopVpnRoutes.snapshot() }
                takeover = detector.observe(confirmation)
            }
            if (takeover != null && currentOwner == owner && verifiedConnectionOwner() == owner) {
                yielded = true
                yieldToExternalVpn(owner)
            }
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
