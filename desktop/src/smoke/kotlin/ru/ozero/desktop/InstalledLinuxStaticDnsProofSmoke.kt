package ru.ozero.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.routing.RoutePlan

/** Isolated installed nft DNS lease test; never changes the host resolver. */
internal object InstalledLinuxStaticDnsProofSmoke {
    fun exercise(dependencies: RunDependencies) {
        val profile = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                "outbounds":[{"type":"socks","tag":"peer","server":"192.0.2.2","server_port":1081}],
                "route":{"final":"peer"}}""",
        )
        BundledSingboxRuntime.extract().use { bundle ->
            val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                bundle.runtimeDirectory.resolve("static-dns-policy.json"),
            )
            DesktopPolicyRuntime(store).use { runtime ->
                val outcome = runtime.connectWithOutcome(
                    bundle.createEngine(profile), profile.sourceJson, profile.upstreamHosts,
                    bypassLan = false, ipv6Enabled = false,
                ).get(100, TimeUnit.SECONDS)
                check(outcome == DesktopProxyConnection.StartOutcome.Started)
                try {
                    val alias = Files.readString(Path.of("/sys/class/net/ozero-sbox/ifalias")).trim()
                    check(alias.startsWith("Ozero sing-box "))
                    val id = alias.removePrefix("Ozero sing-box ")
                    val before = LinuxHelperSessionBroker.dnsInspection.inspect(id, 10_000)
                    check(before.getString("leaseId") == id && before.getString("resolver") == "1.1.1.1")
                    InstalledLinuxPolicyTunSmoke.requireRoute(
                        dependencies, "1.1.1.1", RoutePlan.SINGBOX_LINUX_INTERFACE,
                    )
                    awaitInstalledHttpsProbe(
                        "OZERO_INSTALLED_STATIC_DNS_PROOF_LAB", "static-dns-control", "Static DNS",
                    )
                    val after = LinuxHelperSessionBroker.dnsInspection.inspect(id, 10_000)
                    check(before.similar(after)) { "The installed DNS proof owner changed" }
                } finally {
                    check(runtime.disconnect().get(60, TimeUnit.SECONDS))
                }
            }
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies)
        println("OZERO_INSTALLED_STATIC_DNS_PROOF_CLEANUP_OK")
    }
}
