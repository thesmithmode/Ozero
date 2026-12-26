package ru.ozero.desktop

import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DnsMessage
import ru.ozero.desktop.vpn.routing.LinuxRouteConfigurator
import ru.ozero.desktop.vpn.routing.LinuxStartupGuardLease
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.shared.routingui.RoutingPresets

/** Only for the private two-namespace Debian package lab. Never runs as part of normal connection startup. */
internal object InstalledLinuxPolicyTunSmoke {
    private const val PEER = "192.0.2.2"
    internal const val FPTN_PEER = "192.0.2.130"
    private const val PEER_PORT = 1081
    private const val IPV4 = "203.0.113.7"
    private const val IPV6 = "2001:db8::7"
    private const val DNS = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS
    private const val SERVICE_PORT = 18080
    private const val DOMAIN = "ozero.test"

    internal interface LabFiles {
        val markerOwner: String
        val markerWritable: Boolean
        val markedNamespace: String
        val currentNamespace: String
        val resolverLines: List<String>
    }

    internal object SystemLabFiles : LabFiles {
        private val marker = Path.of("/run/ozero-policy-lab/client-netns")
        override val markerOwner get() = Files.getOwner(marker).name
        override val markerWritable get() = Files.isWritable(marker)
        override val markedNamespace get() = Files.readString(marker)
        override val currentNamespace get() = Files.readSymbolicLink(Path.of("/proc/self/ns/net")).toString()
        override val resolverLines get() = Files.readAllLines(Path.of("/etc/resolv.conf"))
    }

    fun requireIsolatedLab(dependencies: RunDependencies) {
        check(dependencies.osName.startsWith("Linux") && dependencies.helperAvailable)
        val files = dependencies.labFiles
        check(files.markerOwner == "root" && !files.markerWritable)
        check(files.markedNamespace.trim() == files.currentNamespace) {
            "The policy smoke is outside its isolated client network namespace"
        }
        requireLabResolver(files.resolverLines, System.getenv("OZERO_INSTALLED_STATIC_DNS_PROOF_LAB") == "1")
        val fptn = System.getenv("OZERO_INSTALLED_POLICY_FPTN") == "1"
        requireLabNetwork(
            dependencies,
            physicalDefault = System.getenv("OZERO_INSTALLED_POLICY_GROUPS") == "1" ||
                System.getenv("OZERO_INSTALLED_POLICY_GFVPN_SECONDARY") == "1" ||
                System.getenv("OZERO_INSTALLED_POLICY_BYEDPI") == "1" ||
                System.getenv("OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB") == "1" ||
                fptn,
            fptn = fptn,
            bridgeAddresses = System.getenv("OZERO_INSTALLED_WARP_FIXTURE_HTTPS") == "1" ||
                System.getenv("OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB") == "1",
        )
    }

    internal fun requireLabResolver(lines: List<String>, staticDns: Boolean = false) {
        val expected = if (staticDns) "nameserver 192.0.2.2" else "nameserver 127.0.0.53"
        check(lines.firstOrNull() == expected)
        check(lines.drop(1).none { it.trimStart().matches(Regex("nameserver(?:\\s.*)?")) }) {
            "Unexpected additional lab DNS server"
        }
    }

    internal fun requireLabNetwork(
        dependencies: RunDependencies,
        physicalDefault: Boolean = false,
        fptn: Boolean = false,
        bridgeAddresses: Boolean = false,
    ) {
        check(!fptn || physicalDefault) { "FPTN lab requires its isolated physical peer" }
        validateLinks(dependencies.output("-o", "link", "show"))
        val expected = if (fptn || bridgeAddresses) "192.0.2.129/30" else "192.0.2.1/30"
        val peer = if (fptn || bridgeAddresses) FPTN_PEER else PEER
        val addresses = Regex("\\binet\\s+(\\S+)").findAll(
            dependencies.output("-4", "-o", "addr", "show", "dev", "lab0"),
        ).map { it.groupValues[1] }.toList()
        check(addresses == listOf(expected)) { "Unexpected policy lab client address" }
        requireRoute(dependencies, peer, "lab0")
        val default = dependencies.output("-4", "route", "show", "default")
        if (physicalDefault) {
            check(default.trim() == "default via $peer dev lab0") { "Unexpected policy lab default route" }
            for (destination in listOf(IPV4, DNS)) requireRoute(dependencies, destination, "lab0")
        } else {
            check(default.isBlank()) { "Unexpected policy lab default route" }
            for (destination in listOf(IPV4, DNS)) {
                check(dependencies.ip("route", "get", destination).exitCode != 0) {
                    "Unexpected pre-existing route to $destination"
                }
            }
        }
        check(dependencies.ip("-6", "route", "get", IPV6).exitCode != 0) {
            "Unexpected pre-existing IPv6 route"
        }
    }

    internal fun validateLinks(links: String) {
        val names = links.lineSequence().filter(String::isNotBlank).map {
            Regex("^\\d+: ([^:@]+)").find(it)?.groupValues?.get(1) ?: error("Invalid policy lab interface")
        }.toList()
        check(names.sorted() == listOf("lab0", "lo")) { "Policy smoke refuses unexpected network interfaces" }
    }

    private fun RunDependencies.output(vararg args: String): String {
        val result = ip(*args)
        check(result.exitCode == 0) { "Policy lab inspection failed: ${args.joinToString(" ")}" }
        return result.stdout
    }

    internal fun requireRoute(dependencies: RunDependencies, destination: String, device: String) {
        val family = if (':' in destination) "-6" else "-4"
        val route = dependencies.output(family, "route", "get", destination)
        check(route.split(Regex("\\s+")).zipWithNext().contains("dev" to device)) {
            "$destination is not routed through $device"
        }
    }

    fun exercise(dependencies: RunDependencies) {
        if (System.getenv("OZERO_INSTALLED_FIXTURE_HANDOVER") == "1") {
            val engine = when {
                System.getenv("OZERO_INSTALLED_WARP_FIXTURE_HTTPS") == "1" -> "warp"
                System.getenv("OZERO_INSTALLED_POLICY_FPTN") == "1" -> "fptn"
                System.getenv("OZERO_INSTALLED_POLICY_BYEDPI") == "1" -> "byedpi"
                System.getenv("OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB") == "1" -> "urnetwork"
                System.getenv("OZERO_INSTALLED_POLICY_NATIVE_HTTPS") == "1" ->
                    checkNotNull(System.getenv("OZERO_INSTALLED_POLICY_NATIVE_ENGINE"))
                System.getenv("OZERO_INSTALLED_POLICY_GFVPN_SECONDARY") == "1" -> "gfvpn"
                System.getenv("OZERO_INSTALLED_SINGBOX_HTTPS_LAB") == "1" -> "singbox"
                else -> error("Unsupported fixture handover engine")
            }
            InstalledLinuxFixtureHandoverSmoke.exercise(engine, dependencies) { exerciseSelected(dependencies) }
        } else {
            exerciseSelected(dependencies)
        }
    }

    private fun exerciseSelected(dependencies: RunDependencies) {
        if (System.getenv("OZERO_INSTALLED_WARP_FIXTURE_HTTPS") == "1") {
            InstalledLinuxWarpPolicyFixtureSmoke.exercise(dependencies)
            return
        }
        if (System.getenv("OZERO_INSTALLED_STATIC_DNS_PROOF_LAB") == "1") {
            InstalledLinuxStaticDnsProofSmoke.exercise(dependencies)
            return
        }
        if (System.getenv("OZERO_INSTALLED_URNETWORK_FIXTURE_HTTPS_LAB") == "1") {
            InstalledLinuxUrnetworkPacketFixtureSmoke.exercise(dependencies)
            return
        }
        if (System.getenv("OZERO_INSTALLED_POLICY_NATIVE_HTTPS") == "1") {
            when (System.getenv("OZERO_INSTALLED_POLICY_NATIVE_ENGINE")) {
                "opera" -> InstalledLinuxNativeProxyPolicySmoke.exerciseOpera(dependencies)
                "masque" -> InstalledLinuxNativeProxyPolicySmoke.exerciseMasque(dependencies)
                else -> error("Unsupported installed native proxy fixture")
            }
            return
        }
        if (System.getenv("OZERO_INSTALLED_POLICY_BYEDPI") == "1") {
            InstalledLinuxByeDpiPolicySmoke.exercise(dependencies)
            return
        }
        if (System.getenv("OZERO_INSTALLED_POLICY_FPTN") == "1") {
            InstalledLinuxFptnPolicySmoke.exercise(dependencies)
            return
        }
        if (System.getenv("OZERO_INSTALLED_POLICY_GFVPN_SECONDARY") == "1") {
            if (System.getenv("OZERO_INSTALLED_GFVPN_SINGLE") == "1") {
                InstalledLinuxGfVpnPolicySmoke.exerciseSingle(dependencies)
            } else {
                InstalledLinuxGfVpnPolicySmoke.exercise(dependencies)
            }
            return
        }
        if (System.getenv("OZERO_INSTALLED_POLICY_GROUPS") == "1") {
            InstalledLinuxPolicyGroupsSmoke.exercise(dependencies)
            return
        }
        InstalledLinuxUrnetworkPreparationSmoke.exercise(dependencies)
        // This ordinary controlled numeric local-proxy scenario uses the real
        // JVM lease owner and exact route handoff, not a raw helper-only probe.
        LinuxRouteConfigurator().createStartupGuardLease().use { guard ->
            exerciseGuardedLocalProxy(dependencies, guard)
        }
        println("OZERO_INSTALLED_JVM_GUARDED_POLICY_TRAFFIC_CLEANUP_OK")
    }

    private fun exerciseGuardedLocalProxy(dependencies: RunDependencies, guard: LinuxStartupGuardLease) {
        BundledSingboxRuntime.extract().use { bundle ->
            val store = createLabPolicyStore(bundle.runtimeDirectory.resolve("lab-policy.json"))
            DesktopPolicyRuntime(store, runnerFactory = {
                SingboxPolicyTunRunner.extractGuardedBundled(guard)
            }).use { runtime ->
                exercise(
                    connect = { profile ->
                        runtime.connectWithOutcome(
                            bundle.createEngine(profile),
                            profile.sourceJson,
                            profile.upstreamHosts,
                            bypassLan = false,
                            ipv6Enabled = true,
                            dnsServerAddress = DNS,
                        ).get(100, TimeUnit.SECONDS)
                    },
                    state = { runtime.snapshot().state },
                    verify = { verifySession(dependencies) },
                    disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                )
            }
        }
    }

    internal fun createLabPolicyStore(path: Path): DesktopRoutingPolicyStore =
        DesktopRoutingPolicyStore(path).apply { saveConfig(RoutingPresets.fullTunnel()) }

    internal fun exercise(
        connect: (SingboxDesktopProfile) -> DesktopProxyConnection.StartOutcome,
        state: () -> DesktopVpnController.State,
        verify: () -> Unit,
        disconnect: () -> Boolean,
    ) {
        val profile = SingboxDesktopProfile.parse(
            """
            {
              "inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
              "outbounds":[{"type":"socks","tag":"peer","server":"$PEER","server_port":$PEER_PORT}],
              "route":{"final":"peer"}
            }
            """.trimIndent(),
        )
        val outcome = connect(profile)
        check(outcome == DesktopProxyConnection.StartOutcome.Started) { "Policy TUN failed: $outcome" }
        check(state() == DesktopVpnController.State.ACTIVE_UNVERIFIED)
        verify()
        check(state() == DesktopVpnController.State.ACTIVE_UNVERIFIED) {
            "A failed data path must not be reported as verified"
        }
        check(disconnect()) { "Policy TUN cleanup failed" }
        check(state() == DesktopVpnController.State.STOPPED)
    }

    internal fun verifySession(
        dependencies: RunDependencies,
        query: () -> String = { queryFakeIp(InetSocketAddress(DNS, InstalledDnsProbe.PORT)) },
        resolve: (String) -> List<String> = { host -> InetAddress.getAllByName(host).map { it.hostAddress } },
        request: (String, Int) -> String = { address, port -> requestInstalledHttpMarker(address, port) },
        connect: (String, Int) -> Unit = { address, port ->
            Socket(Proxy.NO_PROXY).use { it.connect(InetSocketAddress(address, port), 2_000) }
        },
    ) {
        requireRoute(dependencies, PEER, "lab0")
        for (destination in listOf(IPV4, IPV6, DNS)) {
            requireRoute(dependencies, destination, RoutePlan.SINGBOX_LINUX_INTERFACE)
        }
        val fakeIp = query()
        val resolved = resolve(DOMAIN)
        check(fakeIp in resolved) { "System resolution did not return the policy DNS answer" }
        requireRoute(dependencies, fakeIp, RoutePlan.SINGBOX_LINUX_INTERFACE)
        println("OZERO_POLICY_DNS_UDP_AND_SYSTEM_OK")
        println("OZERO_POLICY_IPV4_REQUEST_STARTED")
        check(request(IPV4, SERVICE_PORT) == "policy-ipv4")
        println("OZERO_POLICY_IPV4_OK")
        println("OZERO_POLICY_IPV6_REQUEST_STARTED")
        check(request(IPV6, SERVICE_PORT) == "policy-ipv6")
        println("OZERO_POLICY_IPV6_OK")
        awaitInstalledHttpsProbe("OZERO_INSTALLED_SINGBOX_HTTPS_LAB", "singbox-https-control", "sing-box")
        println("OZERO_POLICY_DOMAIN_REQUEST_STARTED")
        check(request(fakeIp, SERVICE_PORT) == "policy-domain")
        println("OZERO_POLICY_DOMAIN_OK")
        // The peer has closed its listener before returning the final marker.
        try {
            connect(PEER, PEER_PORT)
            error("The controlled upstream is still accepting connections")
        } catch (_: ConnectException) {
            // Expected refusal on an otherwise reachable veth peer.
        }
        requireRoute(dependencies, PEER, "lab0")
        requireRoute(dependencies, IPV4, RoutePlan.SINGBOX_LINUX_INTERFACE)
        requireUnavailable { request(IPV4, SERVICE_PORT) }
        requireRoute(dependencies, IPV4, RoutePlan.SINGBOX_LINUX_INTERFACE)
        println("OZERO_POLICY_UPSTREAM_LOSS_CONFIRMED")
    }

    internal fun requireUnavailable(request: () -> String) {
        try {
            request()
        } catch (failure: ProtocolException) {
            throw IllegalStateException("Received an incomplete response after upstream shutdown", failure)
        } catch (_: IOException) {
            return
        }
        error("Policy traffic succeeded after upstream shutdown")
    }

    internal fun queryFakeIp(server: InetSocketAddress): String = DatagramSocket().use { socket ->
        socket.soTimeout = 8_000
        socket.connect(server)
        val query = InstalledDnsProbe.query.copyOfRange(2, InstalledDnsProbe.query.size)
        socket.send(DatagramPacket(query, query.size))
        val packet = DatagramPacket(ByteArray(512), 512)
        socket.receive(packet)
        parseFakeIp(packet.data.copyOf(packet.length))
    }

    internal fun parseFakeIp(reply: ByteArray): String {
        val query = InstalledDnsProbe.query
        val id = ((query[2].toInt() and 0xff) shl 8) or (query[3].toInt() and 0xff)
        val addresses = try {
            DnsMessage.addresses(reply, DOMAIN, expectedType = 1, expectedId = id)
        } catch (failure: IllegalArgumentException) {
            throw IllegalStateException("Invalid policy DNS reply", failure)
        }
        check(reply[6] == 0.toByte() && reply[7] == 1.toByte() && addresses.size == 1) {
            "Expected one policy DNS answer"
        }
        val address = addresses.single().address
        check(address[0] == 198.toByte() && address[1].toInt() in 18..19) { "DNS bypassed policy FakeIP" }
        return addresses.single().hostAddress
    }
}
