package ru.ozero.desktop

internal fun desktopPackageChecks(): DesktopPackageChecks = InstalledPackageChecks

private object InstalledPackageChecks : DesktopPackageChecks {
    override fun byeDpi() = runByeDpiPackageUiSmoke()
    override fun linuxFirstLaunch() = DesktopLinuxFirstLaunchSmoke.run()
    override fun linuxPackage() {
        DesktopLinuxFirstLaunchSmoke.run()
        DesktopLinuxPackageSmoke.run(installedPackageSmoke = true)
    }
    override fun linuxVpn() = InstalledLinuxVpnLifecycleSmoke.run()
    override fun linuxHandover() = InstalledLinuxVpnHandoverSmoke.run()
    override fun linuxGfVpn(): Boolean = if (System.getenv("OZERO_INSTALLED_GFVPN_PUBLIC_CATALOG") == "1") {
        InstalledLinuxGfVpnPublicCatalogSmoke.run()
    } else {
        InstalledLinuxGfVpnSmoke.run()
    }
    override fun windowsPackage(report: (String) -> Unit) = DesktopWindowsPackageSmoke.run(report)
}

internal fun installedWindowsWarpSmokePlan(
    config: ru.ozero.enginewarp.WarpConfig,
    tunnelName: String,
    bypassLan: Boolean,
    egressOnly: Boolean,
): ru.ozero.desktop.vpn.routing.RoutePlan? =
    WindowsWarpRollbackSmokePlan.buildBound(config, tunnelName, bypassLan, egressOnly)

internal fun installedWindowsDirectSmokeRegistry(
    openPipe: (ru.ozero.desktop.vpn.windows.service.WindowsPipeCaller, java.util.UUID) ->
    ru.ozero.desktop.vpn.windows.service.WindowsPacketPipeSession,
): ru.ozero.desktop.vpn.windows.service.WindowsDirectFlowRegistry =
    ru.ozero.desktop.vpn.windows.service.WindowsDirectFlowRegistry(openPipe)
