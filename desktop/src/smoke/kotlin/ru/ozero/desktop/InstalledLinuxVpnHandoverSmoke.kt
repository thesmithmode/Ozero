package ru.ozero.desktop

import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.core.KaringHandover
import ru.ozero.desktop.vpn.core.KARING_DISPATCH_FAILURE_MESSAGE
import ru.ozero.desktop.vpn.core.KARING_DISCONNECT_TIMEOUT_MESSAGE
import ru.ozero.desktop.vpn.core.KaringScheme
import ru.ozero.desktop.vpn.core.defaultKaringHandover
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
    internal const val FOREIGN = "foreign0"
    internal const val DESTINATION = "203.0.113.7"
    internal const val SPLIT = "203.0.113.8"
    internal const val DNS = "1.1.1.1"
    internal const val IPV6_PEER = "2001:db8:2::7"

    fun run(): Unit = runBlocking {
        val dependencies = InstalledLinuxVpnLifecycleSmoke.RealRunDependencies()
        handoverStep("guard") { requirePrivateLab(dependencies) }
        handoverStep("runtime") { runWithBroker(dependencies) }
    }

    private suspend fun runWithBroker(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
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

    internal fun requirePrivateLab(
        dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies,
        flag: String? = System.getenv("OZERO_INSTALLED_POLICY_LAB"),
    ) {
        check(flag == "1")
        check(dependencies.osName.startsWith("Linux") && dependencies.helperAvailable)
        val files = dependencies.labFiles
        check(files.markerOwner == "root" && !files.markerWritable)
        check(files.markedNamespace.trim() == files.currentNamespace)
        InstalledLinuxPolicyTunSmoke.requireLabResolver(files.resolverLines)
        val links = dependencies.ip("-o", "link", "show")
        check(links.exitCode == 0)
        val names = links.stdout.lineSequence().filter(String::isNotBlank).map {
            Regex("^\\d+: ([^:@]+)").find(it)?.groupValues?.get(1) ?: error("Invalid lab link")
        }.toList()
        check(names.size == 3 && names.toSet() == setOf("lo", "lab0", FOREIGN)) { "Unexpected lab interfaces" }
    }

    private suspend fun runWithBundle(dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies) {
        handoverStep("bundle") { BundledSingboxRuntime.extract() }.use { bundle ->
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("handover-policy.json"))
            val config = labConfig()
            store.saveConfig(config)
            val profile = SingboxDesktopProfile.parse(
                """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                    "outbounds":[{"type":"socks","tag":"peer","server":"192.0.2.2","server_port":1081}],
                    "route":{"final":"peer"}}""",
            )
            DesktopPolicyRuntime(store).use { runtime ->
                val ports = RealPorts(dependencies, store, config, profile, runtime) { bundle.createEngine(profile) }
                InstalledLinuxHandoverScenario(ports).runScenarios()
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

    private class RealPorts(
        private val dependencies: InstalledLinuxVpnLifecycleSmoke.RunDependencies,
        private val store: DesktopRoutingPolicyStore,
        private val config: RoutingConfig,
        private val profile: SingboxDesktopProfile,
        private val runtime: DesktopPolicyRuntime,
        private val engine: () -> DesktopProxyEngine,
    ) : InstalledLinuxHandoverPorts {
        override val handover: KaringHandover get() = defaultKaringHandover
        private var session: DesktopPolicyRuntime.PolicySession? = null

        override suspend fun connect(): DesktopEngineStartOutcome {
            val result = runtime.connectWithOutcome(
                engine(), profile.sourceJson, profile.upstreamHosts,
                bypassLan = false, consentHandover = false, ipv6Enabled = false, dnsServerAddress = DNS,
            ).get(100, TimeUnit.SECONDS).toPolicyOutcome(emptyList(), "Policy cleanup failed")
            if (result == DesktopEngineStartOutcome.Started) session = checkNotNull(runtime.currentPolicySession)
            return result
        }

        override fun disconnect(): Boolean {
            val expected = session ?: return false
            val stopped = runtime.disconnectSession(expected).get(60, TimeUnit.SECONDS)
            if (stopped) session = null
            return stopped
        }
        override fun stopped(): Boolean = runtime.snapshot().state == DesktopVpnController.State.STOPPED
        override fun currentOwner(): Boolean = session != null && runtime.currentPolicySession === session
        override fun snapshot(): Set<DesktopVpnRouteOwner>? = DesktopVpnRoutes.snapshot()
        override fun send(connect: Boolean): Boolean = if (connect) {
            KaringScheme.send(true)
        } else {
            KaringScheme.sendVerified(false, snapshot()?.singleOrNull())
        }
        override fun simulateTakeover(): Boolean = runCatching {
            InstalledLinuxFixtureHandoverSmoke.startFixtureCompetitor()
            true
        }.getOrDefault(false)
        override fun markYield() = LinuxHelperSessionBroker.markYieldForActiveLeases()
        override fun route(address: String, device: String) =
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, address, device)
        override fun request(address: String): String = requestInstalledHttpMarker(address, 18080)
        override fun policyUnchanged(): Boolean = store.loadConfig() == config

        override fun verifyDns() {
            val fakeIp = InstalledLinuxPolicyTunSmoke.queryFakeIp(InetSocketAddress(DNS, InstalledDnsProbe.PORT))
            check(fakeIp in InetAddress.getAllByName("ozero.test").map { it.hostAddress })
        }

        override fun verifyIpv6Uplink() {
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, IPV6_PEER, "lab0")
            check(request(IPV6_PEER) == "ipv6-uplink")
        }

        override fun verifyIpv6Blocked() {
            verifyInstalledHandoverIpv6Blocked(dependencies.ip("-6", "route", "get", IPV6_PEER).exitCode) {
                request(IPV6_PEER)
            }
        }

        override fun stage(name: String) {
            println("OZERO_HANDOVER_STAGE $name")
            System.out.flush()
        }
    }
}

internal interface InstalledLinuxHandoverPorts {
    val handover: KaringHandover
    suspend fun connect(): DesktopEngineStartOutcome
    fun disconnect(): Boolean
    fun stopped(): Boolean
    fun currentOwner(): Boolean
    fun snapshot(): Set<DesktopVpnRouteOwner>?
    fun send(connect: Boolean): Boolean
    fun simulateTakeover(): Boolean = send(true)
    fun markYield()
    fun route(address: String, device: String)
    fun request(address: String): String
    fun policyUnchanged(): Boolean
    fun verifyDns()
    fun verifyIpv6Uplink()
    fun verifyIpv6Blocked()
    fun stage(name: String)
    suspend fun pause(millis: Long) = delay(millis)
}

/** The installed adapter and unit tests share the same switching and cleanup decisions. */
internal class InstalledLinuxHandoverScenario(private val ports: InstalledLinuxHandoverPorts) {
    private val foreign = InstalledLinuxVpnHandoverSmoke.FOREIGN
    private val destination = InstalledLinuxVpnHandoverSmoke.DESTINATION
    private val split = InstalledLinuxVpnHandoverSmoke.SPLIT
    private val dns = InstalledLinuxVpnHandoverSmoke.DNS
    private val tunnel = RoutePlan.SINGBOX_LINUX_INTERFACE
    private var running = false
    private var restoreNeeded = false
    private var takeoverBaseline: Set<DesktopVpnRouteOwner> = emptySet()

    suspend fun runScenarios() {
        val failure = runCatching { exercise() }.exceptionOrNull()
        val cleanupFailure = runCatching {
            withContext(NonCancellable) { handoverStep("scenario-cleanup") { cleanup() } }
        }.exceptionOrNull()
        if (failure != null) {
            if (cleanupFailure != null && failure !== cleanupFailure) failure.addSuppressed(cleanupFailure)
            throw failure
        }
        cleanupFailure?.let { throw it }
    }

    private suspend fun exercise() {
        handoverStep("baseline") { verifyForeign() }
        ports.stage("competitor-active")
        handoverStep("start") { startOzero() }
        ports.stage("handover")
        handoverStep("traffic") { verifyTraffic() }
        ports.stage("traffic-dns-split")
        handoverStep("restore") { stopAndRestore() }
        ports.stage("stop-restore")
        handoverStep("rollback") { verifyRollback() }
        ports.stage("rollback")
        handoverStep("takeover") { verifyTakeover() }
        ports.stage("takeover")
        handoverStep("final-dispatch") { check(ports.send(false)) }
        handoverStep("final-owner") { awaitOwner(null) }
        handoverStep("final-uplink") { verifyUplink() }
        handoverStep("final-ipv6") { ports.verifyIpv6Uplink() }
        handoverStep("final-policy") { check(ports.policyUnchanged()) }
    }

    private suspend fun startOzero() {
        var success = false
        var cleanupComplete = false
        var engineInvoked = false
        try {
            val result = try {
                startWithKaringHandover(
                    consent = true, systemVpn = true, engineId = "singbox",
                    handover = ports.handover,
                ) {
                    // A route that appeared after release belongs to another VPN.
                    takeoverBaseline = checkNotNull(ports.snapshot()) { "Route inspection unavailable" }
                    check(takeoverBaseline.isEmpty()) { "External VPN appeared before startup" }
                    engineInvoked = true
                    ports.connect()
                }
            } catch (failure: Exception) {
                val detail = if (engineInvoked) "start-engine-exception" else "start-handover-exception"
                println("OZERO_HANDOVER_DETAIL $detail")
                System.out.flush()
                throw failure
            }
            success = result == DesktopEngineStartOutcome.Started
            if (success) {
                running = true
                restoreNeeded = true
            }
            cleanupComplete = (result as? DesktopEngineStartOutcome.Failed)?.cleanupComplete == true
            if (!success) {
                val detail = handoverStartDetail(result, engineInvoked)
                println("OZERO_HANDOVER_DETAIL $detail")
                handoverHelperCode(result)?.let { println("OZERO_HANDOVER_CODE $it") }
                System.out.flush()
            }
            check(success) { "Handover failed" }
        } finally {
            finishKaringHandover(success, cleanupComplete, ports.handover)
        }
        check(ports.snapshot()?.isEmpty() == true) { "Foreign route remains after startup" }
        ports.route(destination, tunnel)
    }

    private fun verifyForeign() {
        ports.route(destination, foreign)
        check(ports.request(destination) == "foreign")
        ports.verifyIpv6Uplink()
    }

    private fun verifyUplink() {
        ports.route(destination, "lab0")
        check(ports.request(destination) == "uplink")
    }

    private suspend fun stopAndRestore() {
        check(ports.disconnect())
        check(ports.stopped())
        check(ports.snapshot()?.isEmpty() == true)
        running = false
        verifyUplink()
        restoreNeeded = false
        check(ports.send(true))
        awaitOwner(foreign)
        verifyForeign()
    }

    private suspend fun verifyRollback() {
        // Inject a failed start after the real competitor has disconnected.
        val failed = startWithKaringHandover(
            consent = true, systemVpn = true, engineId = "singbox", handover = ports.handover,
        ) {
            check(ports.snapshot()?.isEmpty() == true)
            DesktopEngineStartOutcome.Failed(true, "Injected lab startup failure")
        }
        check(failed is DesktopEngineStartOutcome.Failed)
        awaitOwner(foreign)
        verifyForeign()
        check(ports.policyUnchanged())
    }

    private suspend fun verifyTakeover() {
        handoverStep("takeover-start") { startOzero() }
        handoverStep("takeover-traffic") { verifyTraffic() }
        var observed: Set<DesktopVpnRouteOwner>? = null
        var yielded = false
        val monitor = DesktopVpnTakeoverMonitor(
            snapshot = { ports.snapshot().also { observed = it } },
            pause = { ports.pause(2_000) },
            isCurrentOwner = { ports.currentOwner() && observed?.singleOrNull()?.interfaceName == foreign },
            onTakeover = {
                // A new VPN has taken ownership. Never restore the old one over it.
                restoreNeeded = false
                ports.markYield()
                handoverStep("takeover-stop") { check(ports.disconnect()) }
                running = false
                handoverStep("takeover-stopped") { check(ports.stopped()) }
                yielded = true
            },
            baseline = takeoverBaseline,
        )
        // The private fixture controller simulates an independently started VPN.
        handoverStep("takeover-dispatch") { check(ports.simulateTakeover()) }
        handoverStep("takeover-owner") { awaitOwner(foreign, attempts = 150) }
        repeat(20) {
            if (!yielded) {
                handoverStep("takeover-monitor") { monitor.onNetworkChange() }
                if (!yielded) ports.pause(250)
            }
        }
        handoverStep("takeover-confirm") { check(yielded) { "External VPN takeover was not confirmed" } }
        handoverStep("takeover-restore") {
            awaitOwner(foreign)
            verifyForeign()
            check(ports.policyUnchanged())
        }
    }

    private fun verifyTraffic() {
        handoverStep("traffic-routes") {
            ports.route("192.0.2.2", "lab0")
            ports.route(destination, tunnel)
            // The /32 split is selected by sing-box after the kernel sends it to the TUN.
            ports.route(split, tunnel)
            ports.route(dns, tunnel)
        }
        handoverStep("traffic-ipv6") { ports.verifyIpv6Blocked() }
        handoverStep("traffic-dns") { ports.verifyDns() }
        handoverStep("traffic-proxy") { check(ports.request(destination) == "ozero") }
        handoverStep("traffic-split") { check(ports.request(split) == "split") }
        handoverStep("traffic-policy") { check(ports.policyUnchanged()) }
    }

    private suspend fun awaitOwner(device: String?, attempts: Int = 60) {
        repeat(attempts) {
            val owners = ports.snapshot()
            val matches = if (device == null) {
                owners?.isEmpty() == true
            } else {
                owners?.singleOrNull()?.interfaceName == device
            }
            if (matches) return
            ports.pause(100)
        }
        error("Unexpected external VPN route owner")
    }

    private suspend fun cleanup() {
        if (running && ports.currentOwner()) {
            check(ports.disconnect())
            check(ports.stopped())
            running = false
        } else if (running && ports.stopped()) {
            // A previous stop may have completed before route inspection failed.
            running = false
        }
        if (!running && restoreNeeded && ports.snapshot()?.isEmpty() == true) {
            restoreNeeded = false
            check(ports.send(true))
            awaitOwner(foreign)
        }
    }
}

internal fun verifyInstalledHandoverIpv6Blocked(routeExit: Int, request: () -> String) {
    check(routeExit != 0) { "IPv6 route remains available" }
    InstalledLinuxPolicyTunSmoke.requireUnavailable(request)
}

internal fun handoverStartDetail(result: DesktopEngineStartOutcome, engineInvoked: Boolean): String = when {
    result is DesktopEngineStartOutcome.Failed &&
        result.message == KARING_DISPATCH_FAILURE_MESSAGE -> "start-dispatch-failed"
    result is DesktopEngineStartOutcome.Failed &&
        result.message == KARING_DISCONNECT_TIMEOUT_MESSAGE -> "start-disconnect-timeout"
    result is DesktopEngineStartOutcome.Failed &&
        result.errorCode == "ROUTING_POLICY_UNVERIFIED" -> "start-route-unverified"
    result is DesktopEngineStartOutcome.Failed && !result.cleanupComplete -> "start-cleanup-unconfirmed"
    engineInvoked -> "start-engine-failed"
    else -> "start-before-engine"
}

private val HANDOVER_HELPER_CODES = setOf(
    "ROUTE_CONFLICT", "ROUTING_POLICY_UNVERIFIED", "RESOLVER_ACCESS_DENIED", "RESOLVER_UNAVAILABLE",
    "TUN_UNAVAILABLE", "TOOL_UNSUPPORTED", "WORKER_START_FAILED", "STATE_UNAVAILABLE",
    "SYSTEM_DIRECTORY_UNAVAILABLE", "SYSTEM_COMPONENT_UNTRUSTED", "SYSTEM_COMPONENT_UNAVAILABLE",
    "ROUTES_UNAVAILABLE", "ROUTE_TABLE_IN_USE", "DNS_REDIRECT_FAILED", "HELPER_FAILED",
    "START_CANCELLED", "DEPENDENCY_MISSING", "DNS_SETUP_FAILED", "ENGINE_START_FAILED",
    "DNS_REVERSE_MAPPING_INVALID",
)

internal fun handoverHelperCode(result: DesktopEngineStartOutcome): String? =
    (result as? DesktopEngineStartOutcome.Failed)?.errorCode?.takeIf { it in HANDOVER_HELPER_CODES }

/** Emit only fixed phase names; exception messages may contain private system details. */
private inline fun <T> handoverStep(name: String, block: () -> T): T = try {
    block()
} catch (failure: Throwable) {
    println("OZERO_HANDOVER_APP_ERROR $name")
    System.out.flush()
    throw failure
}
