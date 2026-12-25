package ru.ozero.desktop

/** The launcher has no runtime discovery of external code or user-supplied classes. */
internal interface DesktopPackageChecks {
    fun byeDpi()
    fun linuxFirstLaunch()
    fun linuxPackage()
    fun linuxVpn()
    fun linuxHandover()
    fun linuxGfVpn(): Boolean
    fun windowsPackage(report: (String) -> Unit)
}
