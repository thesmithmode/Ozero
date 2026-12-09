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
    when (urNetworkState) {
        UrnetworkDesktopConnection.State.STOPPED -> false
        UrnetworkDesktopConnection.State.FAILED -> urNetworkCleanupPending
        else -> true
    }
