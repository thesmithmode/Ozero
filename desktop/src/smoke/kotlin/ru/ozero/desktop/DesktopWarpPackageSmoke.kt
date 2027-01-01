package ru.ozero.desktop

import java.security.KeyPairGenerator
import java.security.interfaces.XECPrivateKey
import java.util.Base64
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpRegistrationTransport
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory
import ru.ozero.desktop.vpn.windows.service.DefinitiveWindowsBrokerStopRejection

internal object DesktopWarpPackageSmoke {
    suspend fun verifyGeneratedIpv4OnlyProfile(
        linux: Boolean,
        reportStage: (String) -> Unit = {},
    ) {
        val safeReportStage: (String) -> Unit = { stage -> runCatching { reportStage(stage) } }
        val registration = DesktopWarpAutoConfig(
            transport = GeneratedProfileTransport,
            mirrors = listOf("https://package-smoke.example/api/warp"),
            concurrency = 1,
            totalBudgetMs = 2_000,
            perMirrorTimeoutMs = 1_000,
        ).register()
        val registered = registration.getOrElse { failure ->
            throw IllegalStateException("Packaged IPv4-only WARP registration failed", failure)
        }
        safeReportStage("package:warp-registration-verified")
        val config = registered.profile.config
        check(config.interfaceAddressV6.isBlank()) { "The generated WARP smoke profile must be IPv4-only" }
        safeReportStage("package:warp-profile-verified")
        val runtimeProfile = registered.profile.withConfig(
            config.copy(peerEndpoint = "198.51.100.1:2408"),
        )
        val plan = DesktopWarpRoutePlanFactory.create(
            runtimeProfile.config,
            linux = linux,
            egressOnly = true,
        ).routePlan

        check(plan.egressOnly)
        check(plan.addresses == listOf("10.64.0.2/32"))
        check(plan.tunnelRoutes.isEmpty())
        check(plan.bypassRoutes == listOf("198.51.100.1/32"))
        check(plan.fwmark == (if (linux) 438 else null))
        safeReportStage("package:warp-egress-plan-verified")

        if (!linux) {
            safeReportStage("package:generated-warp-runtime-started")
            verifyWindowsConnectionRoutePlan(runtimeProfile, safeReportStage)
            verifyInstalledWindowsRuntime(runtimeProfile, safeReportStage)
        }
    }

    internal fun verifyWindowsConnectionRoutePlan(
        profile: DesktopWarpProfile,
        reportStage: (String) -> Unit,
    ) {
        var tunnelRoutes: List<String>? = null
        val connection = DesktopWarpConnection(startupOutcomeProvider = { runtimeProfile, bypassLan ->
            val resolved = DesktopWarpRoutePlanFactory.create(
                runtimeProfile.config,
                linux = false,
                bypassLan = bypassLan,
            )
            tunnelRoutes = resolved.routePlan.tunnelRoutes
            DesktopWarpConnection.StartupOutcome.Started(
                session = AutoCloseable {},
                interfaceName = resolved.interfaceName,
                upstreamHosts = resolved.upstreamHosts,
            )
        })
        try {
            reportStage("package:warp-synthetic-connect-started")
            val result = connection.connect(profile, "Installed IPv4-only WARP route plan")
                .get(WINDOWS_RUNTIME_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            check(result == DesktopWarpConnection.StartupAttemptResult.Active) {
                "Windows WARP connection path rejected its IPv4-only route plan: $result"
            }
            check(tunnelRoutes == listOf("0.0.0.0/1", "128.0.0.0/1")) {
                "Windows WARP connection path did not schedule the complete IPv4 route family: $tunnelRoutes"
            }
            reportStage("package:warp-synthetic-session-verified")
        } finally {
            stopAndCloseOrRetry(
                connection,
                "Windows WARP connection path could not release its test session",
                reportStage,
                "warp-synthetic",
            )
            runCatching { reportStage("package:warp-synthetic-cleanup-verified") }
        }
    }

    internal fun verifyInstalledWindowsRuntime(
        profile: DesktopWarpProfile,
        reportStage: (String) -> Unit,
        connection: DesktopWarpConnection = DesktopWarpConnection(
            windowsStartupStageReporter = { stage -> reportStage("package:warp-client-$stage") },
        ),
    ) {
        withSmokeCleanup(
            {
                runCatching { reportStage("package:generated-warp-runtime-stop-started") }
                stopAndCloseOrRetry(
                    connection,
                    "Installed Windows WARP runtime could not clean up the package smoke tunnel",
                    reportStage,
                    "warp-installed",
                )
                runCatching { reportStage("package:generated-warp-runtime-stop-completed") }
                runCatching { reportStage("package:warp-installed-cleanup-verified") }
            },
        ) {
            reportStage("package:warp-installed-connect-started")
            val result = try {
                connection.connectEgressOnly(profile, "Installed IPv4-only WARP smoke")
                    .get(WINDOWS_RUNTIME_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (failure: Throwable) {
                runCatching { reportStage("package:warp-installed-connect-threw-${safeFailureKind(failure)}") }
                throw failure
            }
            reportStage("package:warp-installed-result-${result.stageCode()}")
            if (result != DesktopWarpConnection.StartupAttemptResult.Active) {
                val failureKind = safeFailureKind(connection.snapshot().diagnosticFailure)
                reportStage("package:warp-installed-failure-$failureKind")
            }
            check(result == DesktopWarpConnection.StartupAttemptResult.Active) {
                "Installed Windows WARP runtime rejected the generated IPv4-only profile"
            }
            reportStage("package:warp-installed-connect-verified")
            check(connection.snapshot().state == DesktopWarpConnection.State.ACTIVE_UNVERIFIED) {
                "Installed Windows WARP runtime did not retain the active IPv4-only session"
            }
            reportStage("package:warp-installed-snapshot-verified")
            val target = connection.egressTarget()
                ?: error("Installed Windows WARP runtime did not expose its IPv4 egress target")
            check(target.addresses == listOf("10.64.0.2/32")) {
                "Installed Windows WARP runtime did not preserve the IPv4-only tunnel address"
            }
            check(target.interfaceName.startsWith("ozero")) {
                "Installed Windows WARP runtime returned an invalid tunnel interface identity"
            }
            reportStage("package:generated-warp-runtime-active")
            reportStage("package:warp-installed-egress-verified")
        }
    }

    internal fun DesktopWarpConnection.StartupAttemptResult.stageCode(): String = when (this) {
        DesktopWarpConnection.StartupAttemptResult.Active -> "ACTIVE"
        DesktopWarpConnection.StartupAttemptResult.Cancelled -> "CANCELLED"
        DesktopWarpConnection.StartupAttemptResult.FailedCleanupComplete -> "FAILED_CLEANUP_COMPLETE"
        DesktopWarpConnection.StartupAttemptResult.FailedCleanupLeasePending -> "FAILED_CLEANUP_PENDING"
        DesktopWarpConnection.StartupAttemptResult.NotStarted -> "NOT_STARTED"
    }

    internal fun safeFailureKind(failure: Throwable?): String = when (failure) {
        null -> "NONE"
        is RouteConfigurationException -> "ROUTE_CONFIGURATION"
        is SecurityException -> "SECURITY"
        is IllegalArgumentException -> "ILLEGAL_ARGUMENT"
        is IllegalStateException -> "ILLEGAL_STATE"
        is java.io.IOException -> "IO"
        is UnsupportedOperationException -> "UNSUPPORTED"
        is LinkageError -> "NATIVE_LINKAGE"
        else -> "OTHER"
    }

    private fun stopAndCloseOrRetry(
        connection: DesktopWarpConnection,
        failureMessage: String,
        reportStage: (String) -> Unit,
        stagePrefix: String,
    ) {
        val reportCleanup: (String) -> Unit = { stage -> runCatching { reportStage(stage) } }
        reportCleanup("package:$stagePrefix-cleanup-attempt-1-started")
        val firstStop = runCatching { connection.stopAndClose() }.getOrDefault(false)
        reportCleanup("package:$stagePrefix-cleanup-attempt-1-${if (firstStop) "succeeded" else "failed"}")
        val firstStopFailure = connection.snapshot().diagnosticFailure
        if (!firstStop &&
            firstStopFailure?.cause !is DefinitiveWindowsBrokerStopRejection
        ) {
            check(false) { failureMessage }
        }
        val stopped = if (firstStop) {
            true
        } else {
            reportCleanup("package:$stagePrefix-cleanup-attempt-2-started")
            val secondStop = runCatching { connection.stopAndClose() }.getOrDefault(false)
            reportCleanup("package:$stagePrefix-cleanup-attempt-2-${if (secondStop) "succeeded" else "failed"}")
            secondStop
        }
        check(stopped) { failureMessage }
    }

    private object GeneratedProfileTransport : DesktopWarpRegistrationTransport {
        override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> =
            Result.success(generatedIpv4OnlyProfile())
    }

    private fun generatedIpv4OnlyProfile() = """
        [Interface]
        PrivateKey = ${freshWarpSmokePrivateKey()}
        Address = 10.64.0.2/32
        DNS = 1.1.1.1

        [Peer]
        PublicKey = ${DesktopWarpAutoConfig.CLOUDFLARE_WARP_PEER_PUBKEY}
        AllowedIPs = 0.0.0.0/0
        Endpoint = engage.cloudflareclient.com:2408
    """.trimIndent()

    private const val WINDOWS_RUNTIME_TIMEOUT_SECONDS = 120L
}

internal fun freshWarpSmokePrivateKey(): String {
    val key = KeyPairGenerator.getInstance("X25519").generateKeyPair().private as XECPrivateKey
    val scalar = key.scalar.orElseThrow()
    return try {
        Base64.getEncoder().encodeToString(scalar)
    } finally {
        scalar.fill(0)
    }
}
