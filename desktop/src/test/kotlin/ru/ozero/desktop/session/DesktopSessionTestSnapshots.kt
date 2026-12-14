package ru.ozero.desktop.session

import ru.ozero.desktop.engines.fptn.FptnDesktopConnection
import ru.ozero.desktop.engines.singbox.SingboxDesktopConnection
import ru.ozero.desktop.engines.urnetwork.UrnetworkDesktopConnection
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController

internal fun idleSnapshots() = DesktopEngineSnapshots(
    singbox = SingboxDesktopConnection.Snapshot(DesktopVpnController.State.STOPPED, false, false, null),
    warp = DesktopWarpConnection.Snapshot(DesktopWarpConnection.State.STOPPED, false, null, null, false, null, null),
    proxy = DesktopProxyConnection.Snapshot(DesktopVpnController.State.STOPPED, false, false, null, null),
    byeDpiState = DesktopVpnController.State.STOPPED,
    byeDpiFailure = null,
    byeDpiDiagnosticFailure = null,
    fptn = FptnDesktopConnection.Snapshot(DesktopVpnController.State.STOPPED, false, null),
    urNetwork = UrnetworkDesktopConnection.Snapshot(UrnetworkDesktopConnection.State.STOPPED, null),
)
