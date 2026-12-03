package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import kotlinx.coroutines.runBlocking
import java.util.UUID
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol

internal object DesktopWindowsPackageSmoke {
    fun run() {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows package smoke is available only on Windows"
        }
        check(WindowsElevationGate.currentStatus() == WindowsElevationStatus.UNELEVATED) {
            "Installed Windows package smoke must run with an unelevated UI token"
        }
        runBlocking { DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = false) }
        WindowsNetworkBrokerClient.shared.healthCheck()
        val hevRequest = WindowsNetworkBrokerProtocol.Request.StartHev(
            requestId = UUID.randomUUID(),
            leaseId = UUID.randomUUID(),
            proxyHost = "127.0.0.1",
            proxyPort = 10_999,
            interfaceName = "ozero",
            mtu = 1500,
            ipv4Address = "198.18.0.1",
            ipv6Address = "fc00::1",
            udpMode = true,
            wintunRingCapacityBytes = 4_194_304,
            startupGraceMillis = 250,
            routePlan = RoutePlan(
                interfaceName = "ozero",
                addresses = listOf("198.18.0.1/15", "fc00::1/64"),
                mtu = 1500,
                fwmark = null,
                tunnelRoutes = emptyList(),
                bypassRoutes = listOf("198.51.100.8/32"),
                egressOnly = true,
            ),
        )
        val hev = WindowsNetworkBrokerClient.shared.startHevSession(hevRequest)
        check(!hev.awaitExit(500)) { "Installed HEV broker session exited during startup" }
        hev.close()
        check(hev.awaitExit(100)) { "Installed HEV broker session did not stop" }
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
