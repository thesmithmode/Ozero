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
