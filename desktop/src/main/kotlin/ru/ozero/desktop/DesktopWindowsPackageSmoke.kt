package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.runBlocking

internal object DesktopWindowsPackageSmoke {
    fun run() {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows package smoke is available only on Windows"
        }
        check(WindowsElevationGate.currentStatus() == WindowsElevationStatus.UNELEVATED) {
            "Installed Windows package smoke must run with an unelevated UI token"
        }
        runBlocking { DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = false) }
        ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient.shared.healthCheck()
        val runnerTemp = System.getenv("RUNNER_TEMP")
            ?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: error("The Windows package smoke runner directory is not configured")
        val resultPath = System.getenv("OZERO_WINDOWS_PACKAGE_SMOKE_RESULT")
            ?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: error("The Windows package smoke result path is not configured")
        check(resultPath.parent == runnerTemp) { "The Windows package smoke result must stay in the runner directory" }
        Files.writeString(resultPath, "OZERO_WINDOWS_PACKAGE_SMOKE_OK", Charsets.US_ASCII, CREATE_NEW, WRITE)
    }
}
