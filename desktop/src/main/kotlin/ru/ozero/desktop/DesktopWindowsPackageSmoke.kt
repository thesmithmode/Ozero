package ru.ozero.desktop

import com.sun.jna.Function
import com.sun.jna.Memory
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.windows.WindowsAmneziaWarpServiceIdentity
import ru.ozero.desktop.vpn.windows.WindowsSystemLibraries
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol

internal object DesktopWindowsPackageSmoke {
    private val powershellExecutable by lazy { resolvePowerShellExecutable() }

    fun run(reportStage: (String) -> Unit = {}) {
        check(System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            "Windows package smoke is available only on Windows"
        }
        reportStage("package:platform-verified")
        check(WindowsElevationGate.currentStatus() == WindowsElevationStatus.UNELEVATED) {
            "Installed Windows package smoke must run with an unelevated UI token"
        }
        reportStage("package:unelevated-token-verified")
        reportStage("package:generated-warp-started")
        runBlocking {
            DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(
                linux = false,
                reportStage = reportStage,
            )
        }
        reportStage("package:warp-runtime-verified")
        reportStage("package:health-check-started")
        reportStage("package:broker-health-check-started")
        try {
            WindowsNetworkBrokerClient.shared.healthCheck(UUID.randomUUID()) { stage ->
                runCatching { reportStage("package:broker-health-$stage") }
            }
        } catch (failure: Throwable) {
            reportStage("package:broker-health-check-failed")
            throw failure
        }
        reportStage("package:broker-health-verified")
        reportStage("package:health-verified")
        reportStage("package:warp-rollback-started")
        verifyInstalledWarpFailureRollback(reportStage)
        reportStage("package:warp-rollback-verified")
        reportStage("package:hev-started")
        verifyInstalledHevTraffic(reportStage)
        val userTemp = System.getenv("LOCALAPPDATA")
            ?.let { Path.of(it, "Temp").toAbsolutePath().normalize() }
            ?: error("The Windows package smoke user directory is not configured")
        val resultPath = System.getenv("OZERO_WINDOWS_PACKAGE_SMOKE_RESULT")
            ?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: error("The Windows package smoke result path is not configured")
        check(resultPath.parent == userTemp) { "The Windows package smoke result must stay in the user temp directory" }
        Files.writeString(resultPath, "OZERO_WINDOWS_PACKAGE_SMOKE_OK", Charsets.US_ASCII, CREATE_NEW, WRITE)
    }

    private fun verifyInstalledHevTraffic(reportStage: (String) -> Unit) {
        val destination = "203.0.113.7"
        val prefix = "$destination/32"
        val port = 18_080
        val marker = "OZERO_INSTALLED_WINDOWS_HEV_MARKER"
        val cycles = 2
        val routesBefore = routeSnapshot(setOf(prefix))
        check(routesBefore.isEmpty()) { "The installed HEV probe route already exists" }
        ControlledSocksUpstream(destination, port, marker, cycles).use { upstream ->
            repeat(cycles) { cycle ->
                reportStage(if (cycle == 0) "package:hev-first-start" else "package:hev-reconnect")
                val hevRequest = WindowsNetworkBrokerProtocol.Request.StartHev(
                    requestId = UUID.randomUUID(),
                    leaseId = UUID.randomUUID(),
                    proxyHost = "127.0.0.1",
                    proxyPort = upstream.port,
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
                        tunnelRoutes = listOf(prefix),
                        bypassRoutes = emptyList(),
                    ),
                )
                val hev = WindowsNetworkBrokerClient.shared.startHevSession(hevRequest)
                try {
                    check(!hev.awaitExit(100)) { "Installed HEV broker session exited during startup" }
                    check(routeSnapshot(setOf(prefix)).any { it.startsWith("$prefix|") }) {
                        "Installed HEV did not install the controlled tunnel route"
                    }
                    check(requestInstalledHttpMarker(destination, port).contains(marker)) {
                        "HTTP marker did not return through the installed Windows tunnel"
                    }
                    InstalledDnsProbe.verify(destination)
                    reportStage("package:hev-http-dns-verified")
                } finally {
                    hev.close()
                }
                check(hev.awaitExit(100)) { "Installed HEV broker session did not stop" }
                check(routeSnapshot(setOf(prefix)) == routesBefore) {
                    "Installed HEV did not restore its affected route after disconnect"
                }
                reportStage("package:hev-route-restored")
            }
            upstream.awaitRequests()
        }
        reportStage("package:hev-reconnect-verified")
    }

    private fun verifyInstalledWarpFailureRollback(reportStage: (String) -> Unit) {
        fun reportPhase(phase: InstalledWarpRollbackPhase) {
            runCatching { reportStage("package:warp-rollback-phase-${phase.stage}") }
        }

        reportPhase(InstalledWarpRollbackPhase.PROFILE_AND_ROUTE_PLAN)
        val profile = when (val parsed = DesktopWarpProfile.parse(ROLLBACK_PROFILE)) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("The synthetic Windows WARP rollback profile could not be parsed")
        }
        val routePlan = DesktopWarpRoutePlanFactory.create(profile.config, linux = false).routePlan
        check(routePlan.tunnelRoutes == listOf(TUNNEL_ROUTE)) {
            "The rollback profile must install only its isolated documentation-prefix route"
        }
        check(routePlan.bypassRoutes == listOf(PEER_ROUTE)) {
            "The rollback profile must bypass only its synthetic peer endpoint"
        }
        check(!routePlan.egressOnly && !routePlan.bypassLan) {
            "The rollback profile must exercise the regular WARP route lease"
        }
        val prefixes = buildSet {
            addAll(routePlan.addresses)
            addAll(routePlan.tunnelRoutes)
            addAll(routePlan.bypassRoutes)
            addAll(routePlan.warpTelegramRoutes.map { it.destinationPrefix })
        }
        reportPhase(InstalledWarpRollbackPhase.INITIAL_ROUTE_SNAPSHOT)
        val routesBefore = routeSnapshot(prefixes, reportStage)
        check(routesBefore.isEmpty()) {
            "The installed WARP smoke route prefixes already exist before startup: ${routesBefore.joinToString()}"
        }
        val connection = DesktopWarpConnection()
        val productionStartup = connection.startupOutcomeProvider
        val injectedFailure = IllegalStateException("Installed WARP rollback smoke failure")
        var failureInjectedAfterLease = false
        var installedTunnelName: String? = null
        connection.startupOutcomeProvider = { runtimeProfile, bypassLan ->
            when (val outcome = productionStartup(runtimeProfile, bypassLan)) {
                is DesktopWarpConnection.StartupOutcome.Failed -> outcome
                is DesktopWarpConnection.StartupOutcome.Started -> {
                    val tunnelName = outcome.interfaceName
                    val verificationFailure = runCatching {
                        check(tunnelName != null) {
                            "Installed WARP service did not return its tunnel identity"
                        }
                        check(warpTunnelServiceExists(tunnelName)) {
                            "Installed WARP tunnel service was not registered before the injected failure"
                        }
                    }.exceptionOrNull()
                    if (verificationFailure != null) {
                        DesktopWarpConnection.StartupOutcome.Failed(
                            failure = verificationFailure,
                            pendingCleanup = outcome.session,
                        )
                    } else {
                        installedTunnelName = requireNotNull(tunnelName)
                        failureInjectedAfterLease = true
                        DesktopWarpConnection.StartupOutcome.Failed(
                            failure = injectedFailure,
                            pendingCleanup = outcome.session,
                        )
                    }
                }
            }
        }
        try {
            reportPhase(InstalledWarpRollbackPhase.START_AND_INJECT_FAILURE)
            val result = connection.connect(profile, "Synthetic installed WARP rollback smoke")
                .get(120, TimeUnit.SECONDS)
            check(result == DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending) {
                "The installed WARP connection did not expose the injected post-lease failure: $result"
            }
            check(failureInjectedAfterLease) {
                "The controlled WARP error was not injected after the installed service lease began"
            }
            check(connection.snapshot().diagnosticFailure === injectedFailure) {
                "The installed WARP connection did not retain the controlled startup failure"
            }
            reportPhase(InstalledWarpRollbackPhase.ACTIVE_LEASE_ROUTE_SNAPSHOT)
            val routesDuringLease = routeSnapshot(prefixes)
            check(routesDuringLease.any { it.startsWith("$TUNNEL_ROUTE|") }) {
                "The installed WARP lease did not install its isolated tunnel route"
            }
            check(routesDuringLease != routesBefore) {
                "The installed WARP lease did not change any route in its isolated route set"
            }
            reportPhase(InstalledWarpRollbackPhase.STOP_FAILED_START_LEASE)
            check(connection.stopAndClose()) {
                "The installed WARP connection could not roll back its failed-start lease"
            }
            reportPhase(InstalledWarpRollbackPhase.STOPPED_STATE_CHECK)
            check(connection.snapshot().state == DesktopWarpConnection.State.STOPPED) {
                "The installed WARP connection did not return to STOPPED after rollback"
            }
            reportPhase(InstalledWarpRollbackPhase.RESTORED_ROUTE_SNAPSHOT)
            check(routeSnapshot(prefixes) == routesBefore) {
                "The installed WARP rollback did not restore its affected route snapshot exactly"
            }
            val tunnelName = requireNotNull(installedTunnelName)
            reportPhase(InstalledWarpRollbackPhase.TUNNEL_SERVICE_ABSENCE)
            check(!warpTunnelServiceExists(tunnelName)) {
                "The installed WARP rollback left its AmneziaWG tunnel service registered"
            }
        } finally {
            val cleanupSucceeded = runCatching { connection.stopAndClose() }
                .onFailure { reportPhase(InstalledWarpRollbackPhase.FINAL_CLEANUP_FAILED) }
                .getOrThrow()
            if (!cleanupSucceeded) {
                reportPhase(InstalledWarpRollbackPhase.FINAL_CLEANUP_FAILED)
                error("The installed WARP rollback smoke could not complete final lease cleanup")
            }
        }
    }

    private enum class InstalledWarpRollbackPhase(val stage: String) {
        PROFILE_AND_ROUTE_PLAN("profile-and-route-plan"),
        INITIAL_ROUTE_SNAPSHOT("initial-route-snapshot"),
        START_AND_INJECT_FAILURE("start-and-inject-failure"),
        ACTIVE_LEASE_ROUTE_SNAPSHOT("active-lease-route-snapshot"),
        STOP_FAILED_START_LEASE("stop-failed-start-lease"),
        STOPPED_STATE_CHECK("stopped-state-check"),
        RESTORED_ROUTE_SNAPSHOT("restored-route-snapshot"),
        TUNNEL_SERVICE_ABSENCE("tunnel-service-absence"),
        FINAL_CLEANUP_FAILED("final-cleanup-failed"),
    }

    private fun routeSnapshot(
        prefixes: Set<String>,
        reportStage: ((String) -> Unit)? = null,
    ): List<String> {
        require(prefixes.isNotEmpty()) { "The installed WARP rollback smoke has no routes to snapshot" }
        val routeQuery = """
            ${'$'}ErrorActionPreference = 'Stop'
            try {
                ${'$'}prefixes = ${'$'}env:OZERO_ROUTE_PREFIXES -split ';' | Where-Object { ${'$'}_ }
                ${'$'}routes = @(Get-NetRoute -PolicyStore ActiveStore -ErrorAction Stop)
                ${'$'}rows = foreach (${'$'}route in ${'$'}routes) {
                    if (${'$'}prefixes -contains ${'$'}route.DestinationPrefix) {
                        @(
                            ${'$'}route.DestinationPrefix
                            ${'$'}route.InterfaceIndex
                            ${'$'}route.NextHop
                            ${'$'}route.RouteMetric
                            ${'$'}route.Protocol
                            ${'$'}route.State
                        ) -join '|'
                    }
                }
                ${'$'}rows | Sort-Object
                exit 0
            } catch {
                exit 1
            }
        """.trimIndent()
        reportStage?.let { runCatching { it("package:warp-rollback-route-query-launch-started") } }
        val output = runPowerShellSnapshot(
            PowerShellSnapshotRequest(
                operation = "route snapshot",
                query = routeQuery,
                environmentVariables = mapOf("OZERO_ROUTE_PREFIXES" to prefixes.sorted().joinToString(";")),
                timeoutSeconds = 20,
                reportStage = reportStage,
                outputReadFailureMessage = "Could not read Windows PowerShell route snapshot output",
                snapshotFailureMessage = "The installed WARP rollback route snapshot failed",
                timeoutMessage = "The installed WARP rollback route snapshot timed out",
            ),
        )
        return output.lineSequence().filter { it.isNotBlank() }.toList()
    }

    private fun warpTunnelServiceExists(tunnelName: String): Boolean {
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "The installed WARP rollback returned an invalid tunnel identity"
        }
        val serviceQuery = """
            ${'$'}serviceNames = ${'$'}env:OZERO_WARP_SERVICE_NAMES -split ';'
            Get-Service -Name ${'$'}serviceNames -ErrorAction SilentlyContinue |
                Select-Object -ExpandProperty Name
        """.trimIndent()
        val output = runPowerShellSnapshot(
            PowerShellSnapshotRequest(
                operation = "service snapshot",
                query = serviceQuery,
                environmentVariables = mapOf(
                    "OZERO_WARP_SERVICE_NAMES" to
                        WindowsAmneziaWarpServiceIdentity.names(tunnelName).joinToString(";"),
                ),
                timeoutSeconds = 15,
                outputReadFailureMessage = "Could not read Windows PowerShell service snapshot output",
                snapshotFailureMessage = "The installed WARP service snapshot failed",
                timeoutMessage = "The installed WARP service snapshot timed out",
            ),
        ).trim()
        return output.isNotEmpty()
    }

    private fun resolvePowerShellExecutable(): Path {
        val bufferSize = 32768
        val buffer = Memory(bufferSize.toLong() * 2L)
        buffer.clear()
        val length = WindowsSystemLibraries.kernel32.getFunction("GetSystemDirectoryW", Function.ALT_CONVENTION)
            .invokeInt(arrayOf(buffer, bufferSize))
        check(length > 0 && length < bufferSize) { "Could not resolve the Windows system directory" }
        val systemDirectory = Path.of(buffer.getWideString(0L))
        check(systemDirectory.isAbsolute && Files.isDirectory(systemDirectory)) {
            "The Windows system directory is invalid"
        }
        val executable = systemDirectory.resolve("WindowsPowerShell").resolve("v1.0").resolve("powershell.exe")
        check(Files.isRegularFile(executable)) { "Windows PowerShell was not found in the system directory" }
        return executable
    }

    private data class PowerShellSnapshotRequest(
        val operation: String,
        val query: String,
        val environmentVariables: Map<String, String>,
        val timeoutSeconds: Long,
        val reportStage: ((String) -> Unit)? = null,
        val outputReadFailureMessage: String,
        val snapshotFailureMessage: String,
        val timeoutMessage: String,
    )

    private fun runPowerShellSnapshot(request: PowerShellSnapshotRequest): String {
        val tempDirectory = localUserTempDirectory()
        val tempFiles = mutableListOf<Path>()
        var process: Process? = null
        var failure: Throwable? = null
        try {
            val stdinFile = Files.createTempFile(tempDirectory, "ozero-warp-${request.operation}-", ".stdin")
            tempFiles.add(stdinFile)
            val outputFile = Files.createTempFile(tempDirectory, "ozero-warp-${request.operation}-", ".output")
            tempFiles.add(outputFile)
            val processBuilder = ProcessBuilder(
                powershellExecutable.toString(),
                "-NoLogo",
                "-NoProfile",
                "-NonInteractive",
                "-EncodedCommand",
                Base64.getEncoder().encodeToString(request.query.toByteArray(Charsets.UTF_16LE)),
            ).redirectInput(stdinFile.toFile())
                .redirectOutput(outputFile.toFile())
                .redirectErrorStream(true)
                .apply { request.environmentVariables.forEach { (name, value) -> environment()[name] = value } }
            process = startPowerShellSnapshot(processBuilder, request)
            request.reportStage?.let { runCatching { it("package:warp-rollback-route-query-process-started") } }
            if (!process.waitFor(request.timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    error("Windows PowerShell did not exit after termination was requested")
                }
                error(request.timeoutMessage)
            }
            request.reportStage?.let { runCatching { it("package:warp-rollback-route-query-process-exited") } }
            val output = readPowerShellSnapshotOutput(outputFile, request)
            request.reportStage?.let { runCatching { it("package:warp-rollback-route-query-output-read") } }
            check(process.exitValue() == 0) { request.snapshotFailureMessage }
            return output
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            cleanupPowerShellSnapshot(process, tempFiles, failure)
        }
    }

    private fun startPowerShellSnapshot(builder: ProcessBuilder, request: PowerShellSnapshotRequest): Process = try {
        builder.start()
    } catch (launchFailure: IOException) {
        val wrappedFailure = IOException(
            "Could not start Windows PowerShell for the installed WARP ${request.operation}",
            launchFailure,
        )
        reportPowerShellLaunchFailure(request, wrappedFailure)
        throw wrappedFailure
    }

    private fun reportPowerShellLaunchFailure(request: PowerShellSnapshotRequest, failure: IOException) {
        if (request.operation != "route snapshot") return
        val failureCode = windowsProcessLaunchFailureCode(failure)
        request.reportStage?.let {
            runCatching { it("package:warp-rollback-route-query-launch-failed-$failureCode") }
        }
    }

    private fun readPowerShellSnapshotOutput(file: Path, request: PowerShellSnapshotRequest): String = try {
        Files.newInputStream(file).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (readFailure: IOException) {
        request.reportStage?.let {
            runCatching { it("package:warp-rollback-route-query-output-read-failed") }
        }
        throw IOException(request.outputReadFailureMessage, readFailure)
    }

    private fun cleanupPowerShellSnapshot(process: Process?, tempFiles: List<Path>, failure: Throwable?) {
        var cleanupFailure: IOException? = null
        process?.takeIf { it.isAlive }?.let { running ->
            running.destroyForcibly()
            if (!running.waitFor(5, TimeUnit.SECONDS)) {
                cleanupFailure = IOException("Windows PowerShell did not stop during snapshot cleanup")
            }
        }
        tempFiles.asReversed().forEach { path ->
            try {
                Files.deleteIfExists(path)
            } catch (deleteFailure: IOException) {
                if (cleanupFailure == null) {
                    cleanupFailure = IOException("Could not remove Windows PowerShell snapshot temporary files")
                }
                cleanupFailure?.addSuppressed(deleteFailure)
            }
        }
        cleanupFailure?.let { cleanup ->
            if (failure != null) failure.addSuppressed(cleanup) else throw cleanup
        }
    }

    private fun localUserTempDirectory(): Path {
        val localAppData = System.getenv("LOCALAPPDATA")
            ?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: error("The Windows package smoke user directory is not configured")
        val tempDirectory = localAppData.resolve("Temp")
        check(Files.isDirectory(tempDirectory)) { "The Windows package smoke user temp directory is unavailable" }
        check(tempDirectory.toRealPath().startsWith(localAppData.toRealPath())) {
            "The Windows package smoke temp directory is outside the local user data directory"
        }
        return tempDirectory
    }

    private const val TUNNEL_ROUTE = "192.0.2.77/32"
    private const val PEER_ROUTE = "198.51.100.1/32"
    private val ROLLBACK_PROFILE = """
        [Interface]
        PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        Address = 192.0.2.9/32
        DNS = 192.0.2.53

        [Peer]
        PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        AllowedIPs = $TUNNEL_ROUTE
        Endpoint = 198.51.100.1:2408
    """.trimIndent()
}
