package ru.ozero.desktop

internal fun desktopPackageChecks(): DesktopPackageChecks =
    error("Installed-package checks are only available in acceptance builds")

/** Release builds never admit the isolated acceptance route plan. */
internal fun installedWindowsWarpSmokePlan(
    config: ru.ozero.enginewarp.WarpConfig,
    tunnelName: String,
    bypassLan: Boolean,
    egressOnly: Boolean,
): ru.ozero.desktop.vpn.routing.RoutePlan? = null

/** Release services never install the acceptance-only Direct flow registry. */
internal fun installedWindowsDirectSmokeRegistry(
    openPipe: (ru.ozero.desktop.vpn.windows.service.WindowsPipeCaller, java.util.UUID) ->
        ru.ozero.desktop.vpn.windows.service.WindowsPacketPipeSession,
): ru.ozero.desktop.vpn.windows.service.WindowsDirectFlowRegistry? = null
