package ru.ozero.desktop

import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal enum class DesktopPowerDiscState { Off, Connecting, Connected }

internal fun desktopHomeBackdropState(
    singbox: SingboxDesktopConnection.Snapshot,
    warp: DesktopWarpConnection.Snapshot,
    proxy: DesktopProxyConnection.Snapshot,
    byeDpi: DesktopVpnController.State,
): OzeroDesktopBackdropState = when {
    byeDpi == DesktopVpnController.State.VERIFIED ||
        warp.state == DesktopWarpConnection.State.VERIFIED ||
        proxy.state == DesktopVpnController.State.VERIFIED ||
        singbox.state == DesktopVpnController.State.VERIFIED -> OzeroDesktopBackdropState.Connected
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
        warp.operationPending -> OzeroDesktopBackdropState.Connecting
    else -> OzeroDesktopBackdropState.Off
}

internal fun DesktopVpnController.State.toDesktopPowerDiscState(
    operationPending: Boolean = false,
    disconnecting: Boolean = false,
): DesktopPowerDiscState = when {
    this == DesktopVpnController.State.VERIFIED -> DesktopPowerDiscState.Connected
    operationPending || disconnecting || isConnectingState() -> DesktopPowerDiscState.Connecting
    isUnverifiedState() -> DesktopPowerDiscState.Connecting
    else -> DesktopPowerDiscState.Off
}

private fun DesktopVpnController.State.isConnectingState(): Boolean =
    this == DesktopVpnController.State.STARTING || this == DesktopVpnController.State.STOPPING

private fun DesktopVpnController.State.isUnverifiedState(): Boolean =
    this == DesktopVpnController.State.ACTIVE_UNVERIFIED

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
    snapshot.state == DesktopVpnController.State.ACTIVE_UNVERIFIED -> "Проверка подключения…"
    snapshot.state == DesktopVpnController.State.VERIFIED -> "Подключено"
    snapshot.state == DesktopVpnController.State.STOPPING -> "Отключение…"
    snapshot.state == DesktopVpnController.State.FAILED -> "Ошибка"
    else -> "Отключено"
}
