package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopEngineOption
import ru.ozero.desktop.vpn.core.cancelKaringHandover

internal fun DesktopAppState.cancelGfVpnStart(owner: DesktopEngineSwitch.Cancellation) {
    Thread({
        engineSwitch.cancelAttempt(owner) {
            cancelKaringHandover(DesktopEngineOption.GFVPN.name)
            cancelDesktopEngineOwner(DesktopEngineOption.GFVPN.name)
        }
    }, "ozero-gfvpn-cancel").apply { isDaemon = true }.start()
}

internal fun DesktopAppState.cancelEngineStart(engineId: String): Boolean {
    val attemptCancelled = engineSwitch.cancelAttempt(engineId)
    if (attemptCancelled == false) return false
    val handoverCancelled = cancelKaringHandover(engineId)
    val engineCancelled = cancelDesktopEngineOwner(engineId)
    return attemptCancelled == true || handoverCancelled || engineCancelled
}

internal fun DesktopAppState.cancelDesktopEngineOwner(engineId: String): Boolean =
    when (engineId) {
        DesktopEngineOption.WARP.name -> cancelWarpConnect()
        DesktopEngineOption.FPTN.name ->
            cancelDesktopStarts(fptnConnection::cancelConnect, policyRuntime::cancelConnect)
        DesktopEngineOption.BYEDPI.name ->
            cancelDesktopStarts(policyRuntime::cancelConnect, byeDpiRuntime::cancelConnect)
        DesktopEngineOption.URNETWORK.name ->
            cancelDesktopStarts(policyRuntime::cancelConnect, urNetworkConnection::cancelConnect)
        DesktopEngineOption.SINGBOX.name ->
            cancelDesktopStarts(manualProxyOwner::cancelStart, policyRuntime::cancelConnect, connection::cancelConnect)
        else -> policyRuntime.cancelConnect()
    }

// A prepared egress and its policy can both still be starting. Always signal both owners.
internal fun cancelDesktopStarts(vararg cancel: () -> Boolean): Boolean {
    var accepted = false
    for (cancelStart in cancel) {
        if (cancelStart()) accepted = true
    }
    return accepted
}
