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
    override fun linuxGfVpn(): Boolean = InstalledLinuxGfVpnSmoke.run()
    override fun windowsPackage(report: (String) -> Unit) = DesktopWindowsPackageSmoke.run(report)
}

internal fun installedWindowsWarpSmokePlan(
    config: ru.ozero.enginewarp.WarpConfig,
    tunnelName: String,
    bypassLan: Boolean,
    egressOnly: Boolean,
): ru.ozero.desktop.vpn.routing.RoutePlan? =
    WindowsWarpRollbackSmokePlan.build(config, tunnelName, bypassLan, egressOnly)
