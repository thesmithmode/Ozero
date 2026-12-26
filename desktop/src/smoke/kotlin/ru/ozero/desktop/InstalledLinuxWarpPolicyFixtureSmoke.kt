package ru.ozero.desktop

import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver

/** Installed production WARP egress and policy TUN against a synthetic private AWG peer. */
internal object InstalledLinuxWarpPolicyFixtureSmoke {
    fun exercise(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
        stage("profile")
        val file = Path.of("/run/ozero-policy-lab/warp-fixture.conf")
        check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) && Files.getOwner(file).name == "root")
        check(!Files.isWritable(file) && Files.size(file) in 1..4096)
        val profile = (DesktopWarpProfile.parse(Files.readString(file)) as? DesktopWarpProfileResult.Parsed)
            ?.profile ?: error("Invalid synthetic WARP profile")
        check(profile.config.peerEndpoint == "192.0.2.130:2408")
        val fallback = System.getenv("OZERO_INSTALLED_WARP_DNS_FALLBACK_FIXTURE") == "1"
        val resolver = if (fallback) {
            UpstreamBypassResolver(lookup = { host ->
                check(host == "warp.fixture.test")
                arrayOf(InetAddress.getByName("192.0.2.10"), InetAddress.getByName("192.0.2.130"))
            })
        } else {
            null
        }
        val selected = if (fallback) {
            profile.withConfig(profile.config.copy(peerEndpoint = "warp.fixture.test:2408"))
        } else {
            profile
        }
        stage("egress_start")
        DesktopWarpConnection(upstreamResolver = resolver).use { connection ->
            val started = connection.connectEgressOnly(selected, "Fixture", ipv6Enabled = false)
                .get(100, TimeUnit.SECONDS)
            if (started != DesktopWarpConnection.StartupAttemptResult.Active) {
                stage("egress_failed")
                error("Synthetic WARP egress did not become active")
            }
            stage("egress_active")
            val egress = checkNotNull(connection.egressTarget())
            check(egress.peerHandshakeConfirmed && egress.parentHelperLeaseId != null)
            BundledSingboxRuntime.extract().use { bundle ->
                val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                    bundle.runtimeDirectory.resolve("warp-fixture-policy.json"),
                )
                DesktopPolicyRuntime(store).use { runtime ->
                    val target = PolicyTunTargetBridge.fromWarp(
                        "warp", egress, AutoCloseable { connection.closeEgressSession() },
                        isAlive = {
                            connection.snapshot().state in setOf(
                                DesktopWarpConnection.State.ACTIVE_UNVERIFIED,
                                DesktopWarpConnection.State.VERIFIED,
                            )
                        },
                    )
                    InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                        disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                        stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                    ) {
                        stage("policy_start")
                        val result = runtime.startTargets(
                            listOf(target), bypassLan = false, ipv6Enabled = false, dnsServerAddress = "1.1.1.1",
                        ).get(100, TimeUnit.SECONDS)
                        if (result != DesktopProxyConnection.StartOutcome.Started) {
                            stage("policy_failed")
                            error("Synthetic WARP policy did not start")
                        }
                        stage("policy_started")
                        check(runtime.snapshot().liveEngineIds == listOf("warp"))
                        stage("route_check")
                        InstalledLinuxPolicyTunSmoke.requireRoute(
                            dependencies, "203.0.113.14", RoutePlan.SINGBOX_LINUX_INTERFACE,
                        )
                        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, "192.0.2.130", "lab0")
                        stage("await_https")
                        awaitInstalledHttpsProbe("OZERO_INSTALLED_WARP_FIXTURE_HTTPS", "warp-https-control", "WARP")
                        if (fallback) println("OZERO_INSTALLED_WARP_DNS_FALLBACK_FIXTURE_OK")
                    }
                }
            }
        }
        println("OZERO_INSTALLED_WARP_POLICY_FIXTURE_CLEANUP_OK")
    }

    private fun stage(value: String) {
        println("OZERO_WARP_POLICY_FIXTURE_APP_STAGE=$value")
    }
}
