package ru.ozero.desktop.vpn.windows.service

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal class WindowsClassifierRuntimeSecurity(
    private val environment: (String) -> String?,
    private val requireSecureDirectory: (Path) -> Unit,
    private val runAcl: (Path, Path, String, Array<out String>) -> Unit,
) {
    fun grantRead(directory: Path, sid: String, inherit: Boolean) {
        require(sid.matches(Regex("S-1-(?:[0-9]+-)+[0-9]+"))) { "Invalid classifier runtime principal" }
        val systemRoot = environment("SystemRoot") ?: throw IOException("SystemRoot is unavailable")
        val icacls = Path.of(systemRoot, "System32", "icacls.exe")
        val grant = if (inherit) "*$sid:(OI)(CI)RX" else "*$sid:RX"
        runAcl(icacls, directory, "Could not grant classifier runtime read access", arrayOf("/grant:r", grant))
    }

    fun requireDirectory(directory: Path) {
        requireSecureDirectory(directory)
        requireWriteProtection(directory)
    }

    fun requireFile(path: Path) {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "Classifier runtime file is invalid" }
        NativeWindowsNetworkServiceJournalSecurity().verifyNotReparsePoint(path)
        requireWriteProtection(path)
    }

    private fun requireWriteProtection(path: Path) {
        val security = NativeWindowsNetworkServiceJournalSecurity()
        val system = security.systemPrincipal()
        val administrators = security.administratorsPrincipal()
        require(sameWindowsPrincipal(security.owner(path), system)) { "Classifier runtime owner is not LocalSystem" }
        validateWindowsJournalWriteAcl(security.aclEntries(path), system, administrators)
    }
}
