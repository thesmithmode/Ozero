package ru.ozero.desktop

import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun desktopBackupImportBlocked(
    vpnStates: Collection<DesktopVpnController.State>,
    operationPending: Boolean,
    warpSessionPresent: Boolean,
    urNetworkState: UrnetworkDesktopConnection.State,
    urNetworkCleanupPending: Boolean = false,
): Boolean = operationPending ||
    warpSessionPresent ||
    vpnStates.any { it != DesktopVpnController.State.STOPPED } ||
    desktopUrnetworkBlocksBackup(urNetworkState, urNetworkCleanupPending)

internal fun desktopUrnetworkBlocksBackup(state: UrnetworkDesktopConnection.State, cleanupPending: Boolean): Boolean =
    when (state) {
        UrnetworkDesktopConnection.State.STOPPED -> false
        UrnetworkDesktopConnection.State.FAILED -> cleanupPending
        else -> true
    }
