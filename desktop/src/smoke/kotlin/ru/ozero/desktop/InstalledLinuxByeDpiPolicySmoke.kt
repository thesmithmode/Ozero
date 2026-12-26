package ru.ozero.desktop

import java.util.concurrent.TimeUnit
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.byedpi.BundledByeDpiRuntime
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.settings.DesktopByeDpiSettings
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

/** Installed ordinary ByeDPI plus policy TUN, confined to the verified private Linux lab. */
internal object InstalledLinuxByeDpiPolicySmoke {
    private const val DESTINATION = "203.0.113.20"

    fun exercise(dependencies: RunDependencies) {
        val settings = DesktopByeDpiSettings()
        BundledSingboxRuntime.extract().use { bundle ->
            val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                bundle.runtimeDirectory.resolve("byedpi-policy.json"),
            )
            check(preferStandaloneByeDpiPolicy(store.loadConfig(), settings.effectiveArgs()))
            BundledByeDpiRuntime().use { engine ->
                DesktopPolicyRuntime(store).use { runtime ->
                    InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                        disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                        stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                    ) {
                        val outcome = runtime.connectWithOutcome(
                            engine, settings.runtimeConfig(), emptyList(), bypassLan = false,
                            routingEngineId = "byedpi", ipv6Enabled = false,
                        ).get(100, TimeUnit.SECONDS)
                        check(outcome == DesktopProxyConnection.StartOutcome.Started)
                        check(runtime.snapshot().liveEngineIds == listOf("byedpi"))
                        check(runtime.currentPolicySession?.engineId == "byedpi")
                        InstalledLinuxPolicyTunSmoke.requireRoute(
                            dependencies, DESTINATION, RoutePlan.SINGBOX_LINUX_INTERFACE,
                        )
                        awaitInstalledHttpsProbe(
                            "OZERO_INSTALLED_BYEDPI_HTTPS_LAB", "byedpi-https-control", "ByeDPI",
                        )
                        println("OZERO_INSTALLED_BYEDPI_POLICY_HTTPS_OK")
                    }
                }
            }
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies, physicalDefault = true)
        println("OZERO_INSTALLED_BYEDPI_POLICY_CLEANUP_OK")
    }
}
