package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.runBlocking

internal object DesktopWindowsPackageSmoke {
    fun run() {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows package smoke is available only on Windows"
        }
        runBlocking { DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = false) }
        val resultPath = System.getenv("OZERO_WINDOWS_PACKAGE_SMOKE_RESULT")
            ?: error("The Windows package smoke result path is not configured")
        Files.writeString(Path.of(resultPath), "OZERO_WINDOWS_PACKAGE_SMOKE_OK")
    }
}
