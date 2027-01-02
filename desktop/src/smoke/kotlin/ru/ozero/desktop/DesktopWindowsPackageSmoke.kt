package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.forwarder.HevProcessHandle
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.RouteInputs
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute
import ru.ozero.desktop.vpn.windows.WindowsAmneziaWarpServiceIdentity
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerClient
import ru.ozero.desktop.vpn.windows.service.WindowsNetworkBrokerProtocol
import ru.ozero.enginewarp.WarpIniBuilder

internal object DesktopWindowsPackageSmoke {

    fun run(reportStage: (String) -> Unit = {}) = runWith(InstalledDependencies, reportStage)

    internal fun runWith(
        dependencies: Dependencies,
        reportStage: (String) -> Unit = {},
    ) {
        check(dependencies.isWindows()) {
            "Windows package smoke is available only on Windows"
        }
        reportStage("package:platform-verified")
        check(dependencies.elevationStatus() == WindowsElevationStatus.UNELEVATED) {
            "Installed Windows package smoke must run with an unelevated UI token"
        }
        reportStage("package:unelevated-token-verified")
        reportStage("package:generated-warp-started")
        runBlocking {
            dependencies.verifyGeneratedWarp(reportStage)
        }
        reportStage("package:warp-runtime-verified")
        reportStage("package:health-check-started")
        reportStage("package:broker-health-check-started")
        try {
            dependencies.healthCheck(UUID.randomUUID()) { stage ->
                runCatching { reportStage("package:broker-health-$stage") }
            }
        } catch (failure: Throwable) {
            runCatching { reportStage("package:broker-health-check-failed") }
            throw failure
        }
        reportStage("package:broker-health-verified")
        reportStage("package:health-verified")
        reportStage("package:warp-rollback-started")
        dependencies.verifyWarpFailureRollback(reportStage)
        reportStage("package:warp-rollback-verified")
        reportStage("package:hev-started")
        dependencies.verifyHevTraffic(reportStage)
        val userTemp = dependencies.environment("LOCALAPPDATA")?.takeIf(String::isNotBlank)
            ?.let { Path.of(it, "Temp").toAbsolutePath().normalize() }
            ?: error("The Windows package smoke user directory is not configured")
        val resultPath = dependencies.environment("OZERO_WINDOWS_PACKAGE_SMOKE_RESULT")?.takeIf(String::isNotBlank)
            ?.let { Path.of(it).toAbsolutePath().normalize() }
            ?: error("The Windows package smoke result path is not configured")
        check(resultPath.parent == userTemp) { "The Windows package smoke result must stay in the user temp directory" }
        dependencies.writeSuccess(resultPath)
    }

    internal interface Dependencies {
        fun isWindows(): Boolean

        fun elevationStatus(): WindowsElevationStatus

        suspend fun verifyGeneratedWarp(reportStage: (String) -> Unit)

        fun healthCheck(requestId: UUID, reportStage: (String) -> Unit)

        fun verifyWarpFailureRollback(reportStage: (String) -> Unit)

        fun verifyHevTraffic(reportStage: (String) -> Unit)

        fun environment(name: String): String?

        fun writeSuccess(resultPath: Path) {
            Files.writeString(resultPath, "OZERO_WINDOWS_PACKAGE_SMOKE_OK", Charsets.US_ASCII, CREATE_NEW, WRITE)
        }
    }

    /** Exercise the installed listener without creating a tunnel or contacting an endpoint. */
    private fun verifyRetiredScopedRequests() {
        val lease = UUID.randomUUID()
        val plan = RoutePlan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            fwmark = null,
            tunnelRoutes = listOf("0.0.0.0/0"),
            bypassRoutes = listOf("198.51.100.1/32"),
            warpTelegramRoutes = listOf(WarpTelegramRoute("ozero123456789", "149.154.175.50/32")),
        )
        val requests = listOf(
            WindowsNetworkBrokerProtocol.Request.AttachWarpPolicy(UUID.randomUUID(), lease, UUID.randomUUID(), plan),
            WindowsNetworkBrokerProtocol.Request.PermitWarpFlow(
                UUID.randomUUID(), lease, UUID.randomUUID(), "ozero123456789", 7, "10.0.0.1", 42000,
                "149.154.175.50",
            ),
        )
        WindowsNetworkBrokerClient.PipeConnection.open().use { pipe ->
            requests.forEach { request ->
                val failure = try {
                    pipe.exchange(request)
                    null
                } catch (rejected: RouteConfigurationException) {
                    rejected
                }
                check(failure?.message?.endsWith("(2)") == true) {
                    "Installed service did not reject a retired scoped request at admission"
                }
            }
            val health = pipe.exchange(WindowsNetworkBrokerProtocol.Request.Health(UUID.randomUUID(), lease))
            check(health.ok) { "Installed service failed its health check after rejecting retired requests" }
        }
    }

    private object InstalledDependencies : Dependencies {
        override fun isWindows(): Boolean = System.getProperty("os.name").startsWith("Windows", ignoreCase = true)

        override fun elevationStatus(): WindowsElevationStatus = WindowsElevationGate.currentStatus()

        override suspend fun verifyGeneratedWarp(reportStage: (String) -> Unit) {
            WindowsPipeProbe.reportAt(WindowsPipeProbe.Point.EARLY, reportStage)
            WindowsPipeProbe.reportPrivate(reportStage)
            DesktopWarpPackageSmoke.verifyGeneratedIpv4OnlyProfile(linux = false, reportStage = reportStage)
        }

        override fun healthCheck(requestId: UUID, reportStage: (String) -> Unit) {
            WindowsNetworkBrokerClient.shared.healthCheck(requestId, reportStage)
            verifyRetiredScopedRequests()
        }

        override fun verifyWarpFailureRollback(reportStage: (String) -> Unit) {
            verifyInstalledWarpFailureRollback(reportStage)
        }

        override fun verifyHevTraffic(reportStage: (String) -> Unit) {
            verifyInstalledHevTraffic(reportStage)
            InstalledWindowsPacketSmoke.run(reportStage)
            WindowsPipeProbe.reportAt(WindowsPipeProbe.Point.LATE, reportStage)
            WindowsPipeProbe.report(reportStage)
            InstalledWindowsDirectSmoke.run(reportStage)
        }

        override fun environment(name: String): String? = System.getenv(name)
    }

    internal fun verifyInstalledHevTraffic(
        reportStage: (String) -> Unit,
        snapshot: (Set<String>) -> List<String> = { routeSnapshot(it) },
        start: (WindowsNetworkBrokerProtocol.Request.StartHev) -> HevProcessHandle = {
            WindowsNetworkBrokerClient.shared.startHevSession(it)
        },
        http: (String, Int, () -> Unit, (String) -> Unit) -> String = ::requestInstalledHttpMarker,
        dns: (String) -> Unit = InstalledDnsProbe::verify,
    ) {
        val destination = "203.0.113.7"
        val prefix = "$destination/32"
        val bypassPrefix = "198.51.100.2/32"
        val observedPrefixes = setOf(prefix, bypassPrefix)
        val port = 18_080
        val marker = "OZERO_INSTALLED_WINDOWS_HEV_MARKER"
        val cycles = 2
        val routesBefore = snapshot(observedPrefixes)
        check(routesBefore.isEmpty()) { "The installed HEV probe route already exists" }
        ControlledSocksUpstream(destination, port, marker, cycles) { stage ->
            runCatching { reportStage("package:hev-upstream-$stage") }
        }.use { upstream ->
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
                    udpMode = false,
                    wintunRingCapacityBytes = 4_194_304,
                    startupGraceMillis = 250,
                    routePlan = RoutePlan(
                        interfaceName = "ozero",
                        addresses = listOf("198.18.0.1/15", "fc00::1/64"),
                        mtu = 1500,
                        fwmark = null,
                        tunnelRoutes = listOf(prefix),
                        bypassRoutes = listOf(bypassPrefix),
                    ),
                )
                val hev = start(hevRequest)
                try {
                    check(!hev.awaitExit(100)) { "Installed HEV broker session exited during startup" }
                    val routesDuringLease = snapshot(observedPrefixes)
                    check(observedPrefixes.all { expected -> routesDuringLease.any { it.startsWith("$expected|") } }) {
                        "Installed HEV did not install its controlled tunnel and bypass routes"
                    }
                    reportStage("package:hev-routes-installed")
                    val response = http(
                        destination,
                        port,
                        { reportStage("package:hev-http-connected") },
                        { stage -> reportStage("package:hev-$stage") },
                    )
                    check(response.contains(marker)) {
                        "HTTP marker did not return through the installed Windows tunnel"
                    }
                    reportStage("package:hev-http-verified")
                    dns(destination)
                    reportStage("package:hev-http-dns-verified")
                } finally {
                    hev.close()
                }
                check(hev.awaitExit(100)) { "Installed HEV broker session did not stop" }
                check(snapshot(observedPrefixes) == routesBefore) {
                    "Installed HEV did not restore its affected routes after disconnect"
                }
                reportStage("package:hev-route-restored")
            }
            upstream.awaitRequests()
        }
        reportStage("package:hev-reconnect-verified")
    }

    internal fun verifyInstalledWarpFailureRollback(
        reportStage: (String) -> Unit,
        snapshot: (Set<String>) -> List<String> = { routeSnapshot(it, reportStage) },
        serviceExists: (String) -> Boolean = { warpTunnelServiceExists(it) },
        startup: ((DesktopWarpProfile, Boolean) -> DesktopWarpConnection.StartupOutcome)? = null,
    ) {
        fun reportPhase(phase: InstalledWarpRollbackPhase) {
            runCatching { reportStage("package:warp-rollback-phase-${phase.stage}") }
        }

        reportPhase(InstalledWarpRollbackPhase.PROFILE_AND_ROUTE_PLAN)
        val profile = when (val parsed = DesktopWarpProfile.parse(WindowsWarpRollbackSmokePlan.profile)) {
            is DesktopWarpProfileResult.Parsed -> parsed.profile
            else -> error("The synthetic Windows WARP rollback profile could not be parsed")
        }
        val prefixes = installedWarpRollbackPrefixes(profile)
        reportPhase(InstalledWarpRollbackPhase.INITIAL_ROUTE_SNAPSHOT)
        val routesBefore = snapshot(prefixes)
        check(routesBefore.isEmpty()) {
            "The installed WARP smoke route prefixes already exist before startup: ${routesBefore.joinToString()}"
        }
        val rollbackStartup = InstalledWarpRollbackStartup(serviceExists, reportStage)
        val connection = DesktopWarpConnection(
            startupOutcomeProvider = startup ?: rollbackStartup::start,
            windowsStartupStageReporter = { stage -> reportStage("package:warp-client-$stage") },
            startupOutcomeDecorator = { _, _, outcome -> rollbackStartup.decorate(outcome) },
        )
        withRollbackCleanup(
            stop = connection::stopAndClose,
            reportFailure = { reportPhase(InstalledWarpRollbackPhase.FINAL_CLEANUP_FAILED) },
        ) {
            reportPhase(InstalledWarpRollbackPhase.START_AND_INJECT_FAILURE)
            val result = connection.connect(profile, "Synthetic installed WARP rollback smoke")
                .get(120, TimeUnit.SECONDS)
            requireInstalledWarpRollbackLease(
                result,
                rollbackStartup.failureInjectedAfterLease,
                connection.snapshot().diagnosticFailure,
            )
            check(connection.snapshot().diagnosticFailure === rollbackStartup.injectedFailure) {
                "The installed WARP connection did not retain the controlled startup failure"
            }
            reportPhase(InstalledWarpRollbackPhase.ACTIVE_LEASE_ROUTE_SNAPSHOT)
            val routesDuringLease = snapshot(prefixes)
            check(routesDuringLease.any { it.startsWith("${WindowsWarpRollbackSmokePlan.TUNNEL_ROUTE}|") }) {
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
            check(snapshot(prefixes) == routesBefore) {
                "The installed WARP rollback did not restore its affected route snapshot exactly"
            }
            val tunnelName = requireNotNull(rollbackStartup.installedTunnelName)
            reportPhase(InstalledWarpRollbackPhase.TUNNEL_SERVICE_ABSENCE)
            check(!serviceExists(tunnelName)) {
                "The installed WARP rollback left its AmneziaWG tunnel service registered"
            }
        }
    }

    internal fun withRollbackCleanup(stop: () -> Boolean, reportFailure: () -> Unit, exercise: () -> Unit) {
        val cleanup = {
            runCatching {
                check(stop()) { "The installed WARP rollback smoke could not complete final lease cleanup" }
            }.onFailure { failure ->
                val reportingFailure = runCatching(reportFailure).exceptionOrNull()
                if (reportingFailure != null && reportingFailure !== failure) failure.addSuppressed(reportingFailure)
            }.getOrThrow()
        }
        withSmokeCleanup(cleanup, exercise = exercise)
    }

    internal fun requireIsolatedRollbackPlan(routePlan: RoutePlan) {
        check(!routePlan.egressOnly && !routePlan.bypassLan) {
            "The rollback profile must exercise the regular WARP route lease"
        }
        check(routePlan.tunnelRoutes == listOf(WindowsWarpRollbackSmokePlan.TUNNEL_ROUTE)) {
            "The rollback profile must install only its isolated documentation-prefix route"
        }
        check(routePlan.bypassRoutes == listOf(WindowsWarpRollbackSmokePlan.PEER_ROUTE)) {
            "The rollback profile must bypass only its synthetic peer endpoint"
        }
    }

    internal fun requireInstalledWarpRollbackLease(
        result: DesktopWarpConnection.StartupAttemptResult,
        failureInjectedAfterLease: Boolean,
        diagnosticFailure: Throwable?,
    ) {
        if (result != DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending) {
            throw IllegalStateException(
                "The installed WARP connection did not expose the injected post-lease failure: $result",
                diagnosticFailure,
            )
        }
        if (!failureInjectedAfterLease) {
            throw IllegalStateException(
                "The controlled WARP error was not injected after the installed service lease began",
                diagnosticFailure,
            )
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

    internal fun routeSnapshot(
        prefixes: Set<String>,
        reportStage: ((String) -> Unit)? = null,
    ): List<String> {
        require(prefixes.isNotEmpty()) { "The installed WARP rollback smoke has no routes to snapshot" }
        return requestObserverSnapshot("ROUTES", prefixes.sorted(), reportStage)
    }

    internal fun warpTunnelServiceExists(
        tunnelName: String,
        observerDirectory: Path? = null,
    ): Boolean {
        require(tunnelName.matches(Regex("(?i)ozero[A-Za-z0-9]{9}"))) {
            "The installed WARP rollback returned an invalid tunnel identity"
        }
        val names = WindowsAmneziaWarpServiceIdentity.names(tunnelName).sorted()
        val output = if (observerDirectory == null) {
            requestObserverSnapshot("SERVICES", names)
        } else {
            requestObserverSnapshotAt(observerDirectory, "SERVICES", names)
        }
        return output.isNotEmpty()
    }

    private fun requestObserverSnapshot(
        operation: String,
        values: List<String>,
        reportStage: ((String) -> Unit)? = null,
    ): List<String> {
        val directory = observerDirectory(System.getenv("OZERO_WINDOWS_ROUTE_OBSERVER_DIRECTORY"))
        return requestObserverSnapshotAt(directory, operation, values, reportStage)
    }

    internal fun observerDirectory(configured: String?): Path {
        check(!configured.isNullOrBlank()) { "The Windows route observer is not configured" }
        return Path.of(configured).toAbsolutePath().normalize()
    }

    internal fun requestObserverSnapshotAt(
        observerDirectory: Path,
        operation: String,
        values: List<String>,
        reportStage: ((String) -> Unit)? = null,
    ): List<String> {
        val directory = observerDirectory.toAbsolutePath().normalize()
        check(Files.isDirectory(directory)) { "The Windows route observer is unavailable" }
        val nonce = UUID.randomUUID().toString()
        val requestDirectory = directory.resolve("requests")
        val responseDirectory = directory.resolve("responses")
        check(Files.isDirectory(requestDirectory) && Files.isDirectory(responseDirectory)) {
            "The Windows route observer is unavailable"
        }
        val requestTemp = requestDirectory.resolve("$nonce.tmp")
        val request = requestDirectory.resolve("$nonce.request")
        val response = responseDirectory.resolve("$nonce.response")
        val operationName = operation.takeIf { it == "ROUTES" || it == "SERVICES" }
            ?: error("The Windows route observer operation is invalid")
        require(
            values.isNotEmpty() &&
                values.size <= MAX_OBSERVER_VALUES &&
                values.all { value ->
                    if (operationName == "ROUTES") {
                        value.matches(OBSERVER_CIDR) && runCatching { RouteInputs.addressPrefix(value) }.isSuccess
                    } else {
                        WindowsAmneziaWarpServiceIdentity.supports(value)
                    }
                },
        ) {
            "The Windows route observer input is invalid"
        }
        Files.writeString(
            requestTemp,
            "$nonce\n$operationName\n${values.joinToString("\n")}\n",
            Charsets.US_ASCII,
            CREATE_NEW,
            WRITE,
        )
        Files.move(requestTemp, request, ATOMIC_MOVE)
        reportStage?.let { runCatching { it("package:warp-rollback-route-query-requested") } }
        awaitObserverResponse(response)
        val lines = Files.readAllLines(response, Charsets.US_ASCII)
        check(lines.firstOrNull() == "OK|$nonce") { "The Windows route observer rejected its snapshot request" }
        val rows = lines.drop(1).filter { it.isNotBlank() }
        if (operationName == "ROUTES") {
            check(
                rows.all { row ->
                    val fields = row.split('|')
                    fields.size == ROUTE_FIELD_COUNT &&
                        fields[0] in values &&
                        fields[1].toIntOrNull()?.let { it > 0 } == true &&
                        fields[2].isNotBlank() &&
                        fields[3].toIntOrNull()?.let { it >= 0 } == true &&
                        fields[4].matches(OBSERVER_FIELD) &&
                        fields[5].matches(OBSERVER_FIELD)
                },
            ) {
                "The Windows route observer returned an invalid route snapshot"
            }
            reportStage?.let { runCatching { it("package:warp-rollback-route-query-result-validated") } }
            return rows.sorted()
        }
        check(rows.all { it in values }) { "The Windows route observer returned an invalid service snapshot" }
        reportStage?.let { runCatching { it("package:warp-rollback-route-query-result-validated") } }
        return rows.sorted()
    }

    internal fun awaitObserverResponse(response: Path, nanoTime: () -> Long = System::nanoTime) {
        val deadline = nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (nanoTime() < deadline && !Files.exists(response)) Thread.sleep(25)
        check(Files.isRegularFile(response)) { "The Windows route observer timed out" }
    }

    private val OBSERVER_CIDR = Regex("[.0-9A-Fa-f:]{1,45}/[0-9]{1,3}")
    private val OBSERVER_FIELD = Regex("[A-Za-z0-9_-]+")
    private const val ROUTE_FIELD_COUNT = 6
    private const val MAX_OBSERVER_VALUES = 64
}

private fun installedWarpRollbackPrefixes(profile: DesktopWarpProfile): Set<String> {
    val routePlan = checkNotNull(
        WindowsWarpRollbackSmokePlan.build(
            profile.config, "ozero123456789", bypassLan = false, egressOnly = false,
        ),
    )
    DesktopWindowsPackageSmoke.requireIsolatedRollbackPlan(routePlan)
    return buildSet {
        addAll(routePlan.addresses)
        addAll(routePlan.tunnelRoutes)
        addAll(routePlan.bypassRoutes)
        addAll(routePlan.warpTelegramRoutes.map { it.destinationPrefix })
    }
}

private class InstalledWarpRollbackStartup(
    private val serviceExists: (String) -> Boolean,
    private val reportStage: (String) -> Unit,
) {
    val injectedFailure = IllegalStateException("Installed WARP rollback smoke failure")
    var failureInjectedAfterLease = false
        private set
    var installedTunnelName: String? = null
        private set

    fun start(requestedProfile: DesktopWarpProfile, bypassLan: Boolean): DesktopWarpConnection.StartupOutcome =
        try {
            checkNotNull(
                WindowsWarpRollbackSmokePlan.build(
                    requestedProfile.config, "ozero123456789", bypassLan, egressOnly = false,
                ),
            ) { "The installed WARP rollback profile changed" }
            val session = WindowsNetworkBrokerClient.shared.startWarpSession(
                WarpIniBuilder.build(requestedProfile.config), bypassLan = false, egressOnly = false,
            ) { stage -> reportStage("package:warp-client-$stage") }
            DesktopWarpConnection.StartupOutcome.Started(session, session.interfaceName)
        } catch (failure: Throwable) {
            DesktopWarpConnection.StartupOutcome.Failed(failure)
        }

    fun decorate(outcome: DesktopWarpConnection.StartupOutcome): DesktopWarpConnection.StartupOutcome =
        when (outcome) {
            is DesktopWarpConnection.StartupOutcome.Failed -> {
                runCatching { reportStage("package:warp-rollback-production-start-failed") }
                runCatching {
                    val kind = DesktopWarpPackageSmoke.safeFailureKind(outcome.failure)
                    reportStage("package:warp-rollback-failure-$kind")
                }
                outcome
            }
            is DesktopWarpConnection.StartupOutcome.Started -> injectFailure(outcome)
        }

    private fun injectFailure(
        outcome: DesktopWarpConnection.StartupOutcome.Started,
    ): DesktopWarpConnection.StartupOutcome.Failed {
        val tunnelName = outcome.interfaceName
        val verificationFailure = runCatching {
            check(tunnelName != null) {
                "Installed WARP service did not return its tunnel identity"
            }
            check(serviceExists(tunnelName)) {
                "Installed WARP tunnel service was not registered before the injected failure"
            }
        }.exceptionOrNull()
        if (verificationFailure != null) {
            runCatching { reportStage("package:warp-rollback-service-verification-failed") }
            return DesktopWarpConnection.StartupOutcome.Failed(
                failure = verificationFailure,
                pendingCleanup = outcome.session,
            )
        }
        runCatching { reportStage("package:warp-rollback-failure-injected") }
        installedTunnelName = requireNotNull(tunnelName)
        failureInjectedAfterLease = true
        return DesktopWarpConnection.StartupOutcome.Failed(
            failure = injectedFailure,
            pendingCleanup = outcome.session,
        )
    }
}
