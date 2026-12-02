package ru.ozero.desktop

import ru.ozero.desktop.engines.warp.DesktopWarpAutoConfig
import ru.ozero.desktop.engines.warp.DesktopWarpRegistrationTransport
import ru.ozero.desktop.vpn.routing.DesktopWarpRoutePlanFactory

internal object DesktopWarpPackageSmoke {
    suspend fun verifyGeneratedIpv4OnlyProfile(linux: Boolean) {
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
        val config = registered.profile.config
        check(config.interfaceAddressV6.isBlank()) { "The generated WARP smoke profile must be IPv4-only" }
        val plan = DesktopWarpRoutePlanFactory.create(
            config.copy(peerEndpoint = "198.51.100.1:2408"),
            linux = linux,
            egressOnly = true,
        ).routePlan

        check(plan.egressOnly)
        check(plan.addresses == listOf("10.64.0.2/32"))
        check(plan.tunnelRoutes.isEmpty())
        check(plan.bypassRoutes == listOf("198.51.100.1/32"))
        check(plan.fwmark == (if (linux) 438 else null))
    }

    private object GeneratedProfileTransport : DesktopWarpRegistrationTransport {
        override suspend fun postJson(url: String, body: String, userAgent: String): Result<String> =
            Result.success(generatedIpv4OnlyProfile)
    }

    private val generatedIpv4OnlyProfile = """
        [Interface]
        PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
        Address = 10.64.0.2/32
        DNS = 1.1.1.1

        [Peer]
        PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
        AllowedIPs = 0.0.0.0/0
        Endpoint = engage.cloudflareclient.com:2408
    """.trimIndent()
}
