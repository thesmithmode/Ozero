package ru.ozero.desktop

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.KaringScheme
import ru.ozero.desktop.vpn.core.finishKaringHandover
import ru.ozero.desktop.vpn.core.startWithKaringHandover
import ru.ozero.desktop.vpn.linux.LinuxHelperSessionBroker
import ru.ozero.desktop.vpn.linux.currentLinuxUid
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

/** Runs only in the private Debian lab. The competitor is a fixture, not Karing. */
internal object InstalledLinuxVpnHandoverSmoke {
    private const val FOREIGN = "foreign0"
    private const val DESTINATION = "203.0.113.7"
    private const val SPLIT = "203.0.113.8"
    private const val DNS = "1.1.1.1"

    fun run(): Unit = runBlocking {
        val dependencies = InstalledLinuxVpnLifecycleSmoke.RealRunDependencies()
        requirePrivateLab(dependencies)
        val helper = AtomicReference<Process?>()
        val uid = currentLinuxUid()
        val broker = LinuxHelperSessionBroker.createClient(
            helperPath = Path.of("/usr/libexec/ozero/ozero-net-helper"),
            startupTimeoutMillis = 15_000,
            defaultRequestTimeoutMillis = 30_000,
            shutdownTimeoutMillis = 30_000,
            processLauncher = { command ->
                ProcessBuilder(InstalledLinuxVpnLifecycleSmoke.brokerCommand(command, false, uid))
                    .start().also(helper::set)
            },
        )
        LinuxHelperSessionBroker.installClientForPackageSmoke(broker).use {
            broker.use { runWithBundle(dependencies) }
        }
        check(helper.get()?.waitFor(10, TimeUnit.SECONDS) == true)
    }

    private fun requirePrivateLab(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
        check(System.getenv("OZERO_INSTALLED_POLICY_LAB") == "1")
        check(dependencies.osName.startsWith("Linux") && dependencies.helperAvailable)
        val files = dependencies.labFiles
        check(files.markerOwner == "root" && !files.markerWritable)
        check(files.markedNamespace.trim() == files.currentNamespace)
        check(files.resolverLines.first() == "nameserver 127.0.0.53")
        val links = dependencies.ip("-o", "link", "show")
        check(links.exitCode == 0)
        val names = links.stdout.lineSequence().filter(String::isNotBlank).map {
            Regex("^\\d+: ([^:@]+)").find(it)?.groupValues?.get(1) ?: error("Invalid lab link")
        }.toSet()
        check(names == setOf("lo", "lab0", FOREIGN)) { "Unexpected lab interfaces" }
    }

    private suspend fun runWithBundle(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
        BundledSingboxRuntime.extract().use { bundle ->
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("handover-policy.json"))
            val config = labConfig()
            store.saveConfig(config)
            val profile = SingboxDesktopProfile.parse(
                """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                    "outbounds":[{"type":"socks","tag":"peer","server":"192.0.2.2","server_port":1081}],
                    "route":{"final":"peer"}}""",
            )
            DesktopPolicyRuntime(store).use { runtime ->
                val lab = Lab(dependencies, store, config, profile, runtime) { bundle.createEngine(profile) }
                lab.runScenarios()
            }
        }
    }

    private fun labConfig() = RoutingConfig(
        groups = listOf(
            RoutingGroup(
                id = "lab-direct",
                name = "Lab direct",
                enabled = true,
                action = RoutingGroupAction.Direct,
                sources = RoutingGroupSources(ipCidrs = listOf("$SPLIT/32")),
            ),
        ),
        privateDirect = false,
    )

    private class Lab(
        private val dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies,
        private val store: DesktopRoutingPolicyStore,
        private val config: RoutingConfig,
        private val profile: SingboxDesktopProfile,
        private val runtime: DesktopPolicyRuntime,
        private val engine: () -> DesktopProxyEngine,
    ) {
        suspend fun runScenarios() {
            verifyForeign()
            stage("competitor-active")
            startOzero()
            stage("handover")
            verifyTraffic()
            stage("traffic-dns-split")
            stopAndRestore()
            stage("stop-restore")
            verifyRollback()
            stage("rollback")
            verifyTakeover()
            stage("takeover")
            check(KaringScheme.send(false))
            awaitOwner(null)
            route(dependencies, DESTINATION, "lab0")
            check(store.loadConfig() == config)
        }

        private suspend fun connect(): DesktopEngineStartOutcome = runtime.connectWithOutcome(
            engine(), profile.sourceJson, profile.upstreamHosts,
            bypassLan = false, ipv6Enabled = false, dnsServerAddress = DNS,
        ).get(100, TimeUnit.SECONDS).toPolicyOutcome(emptyList(), "Policy cleanup failed")

        private suspend fun startOzero() {
            val result = startWithKaringHandover(
                consent = true, systemVpn = true, engineId = "singbox", start = ::connect,
            )
            check(result == DesktopEngineStartOutcome.Started) { "Handover failed" }
            finishKaringHandover(success = true)
            check(DesktopVpnRoutes.snapshot()?.isEmpty() == true)
            route(dependencies, DESTINATION, RoutePlan.SINGBOX_LINUX_INTERFACE)
        }

        private fun verifyForeign() {
            route(dependencies, DESTINATION, FOREIGN)
            check(requestInstalledHttpMarker(DESTINATION, 18080) == "foreign")
        }

        private suspend fun stopAndRestore() {
            check(runtime.disconnect().get(60, TimeUnit.SECONDS))
            check(runtime.snapshot().state == DesktopVpnController.State.STOPPED)
            route(dependencies, DESTINATION, "lab0")
            check(KaringScheme.send(true))
            awaitOwner(FOREIGN)
            verifyForeign()
        }

        private suspend fun verifyRollback() {
            // Inject a failed start after the real competitor has disconnected.
            val failed = startWithKaringHandover(consent = true, systemVpn = true, engineId = "singbox") {
                check(DesktopVpnRoutes.snapshot()?.isEmpty() == true)
                DesktopEngineStartOutcome.Failed(true, "Injected lab startup failure")
            }
            check(failed is DesktopEngineStartOutcome.Failed)
            awaitOwner(FOREIGN)
            verifyForeign()
            check(store.loadConfig() == config)
        }

        private suspend fun verifyTakeover() {
            startOzero()
            verifyTraffic()
            val detector = DesktopVpnTakeoverDetector()
            detector.observe(DesktopVpnRoutes.snapshot())
            check(KaringScheme.send(true))
            var takeover: DesktopVpnRouteOwner? = null
            repeat(20) {
                if (takeover == null) {
                    takeover = detector.observe(DesktopVpnRoutes.snapshot())
                    if (takeover == null) delay(250)
                }
            }
            check(takeover?.interfaceName == FOREIGN) { "External VPN takeover was not confirmed" }
            LinuxHelperSessionBroker.markYieldForActiveLeases()
            check(runtime.disconnect().get(60, TimeUnit.SECONDS))
            awaitOwner(FOREIGN)
            verifyForeign()
            check(store.loadConfig() == config)
        }

        private fun verifyTraffic() {
            route(dependencies, "192.0.2.2", "lab0")
            route(dependencies, DESTINATION, RoutePlan.SINGBOX_LINUX_INTERFACE)
            route(dependencies, DNS, RoutePlan.SINGBOX_LINUX_INTERFACE)
            val fakeIp = InstalledLinuxPolicyTunSmoke.queryFakeIp(InetSocketAddress(DNS, InstalledDnsProbe.PORT))
            check(fakeIp in InetAddress.getAllByName("ozero.test").map { it.hostAddress })
            check(requestInstalledHttpMarker(DESTINATION, 18080) == "ozero")
            check(requestInstalledHttpMarker(SPLIT, 18080) == "split")
            check(store.loadConfig() == config)
        }
    }

    private fun route(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies, address: String, device: String) {
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, address, device)
    }

    private suspend fun awaitOwner(device: String?) {
        repeat(60) {
            val owners = DesktopVpnRoutes.snapshot()
            val matches = if (device == null) {
                owners?.isEmpty() == true
            } else {
                owners?.singleOrNull()?.interfaceName == device
            }
            if (matches) return
            delay(100)
        }
        error("Unexpected external VPN route owner")
    }

    private fun stage(name: String) {
        println("OZERO_HANDOVER_STAGE $name")
        System.out.flush()
    }
}
