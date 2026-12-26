package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.DesktopRuleSetStore
import ru.ozero.desktop.vpn.routing.DnsMessage
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

/** Runs only after the installed smoke has verified its private network namespace. */
internal object InstalledLinuxPolicyGroupsSmoke {
    private const val TUN = RoutePlan.SINGBOX_LINUX_INTERFACE
    private const val DIRECT_DNS = "77.88.8.8"
    private const val DIRECT_IP = "203.0.113.9"
    private const val PORT = 18080
    private const val DNS_ID = 0x4f5a

    fun exercise(dependencies: RunDependencies) {
        BundledSingboxRuntime.extract().use { bundle ->
            val cache = bundle.runtimeDirectory.resolve("ozero/rulesets")
            Files.createDirectories(cache)
            compileRules(bundle, cache)
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("groups-policy.json"))
            val clients = ProcessClients.prepare(bundle.runtimeDirectory)
            for (blockFirst in listOf(true, false)) {
                val config = routingConfig(blockFirst, clients)
                store.saveConfig(config)
                check(store.loadConfig() == config)
                DesktopPolicyRuntime(store, DesktopRuleSetStore(cache, bundledDirectory = null)).use { runtime ->
                    val profile = SingboxDesktopProfile.parse(
                        """
                        {
                          "inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                          "outbounds":[{"type":"socks","tag":"peer","server":"192.0.2.2","server_port":1081}],
                          "route":{"final":"peer"}
                        }
                        """.trimIndent(),
                    )
                    verifyAndDisconnect(
                        disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                        stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                    ) {
                        val outcome = runtime.connectWithOutcome(
                            bundle.createEngine(profile),
                            profile.sourceJson,
                            profile.upstreamHosts,
                            bypassLan = false,
                            ipv6Enabled = true,
                            dnsServerAddress = "1.1.1.1",
                        ).get(100, TimeUnit.SECONDS)
                        check(outcome == DesktopProxyConnection.StartOutcome.Started) { "Group TUN failed: $outcome" }
                        check(runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED)
                        val before = tunBytes()
                        verifyProcessSelectors(dependencies, clients, blockFirst)
                        requireFakeIp(query("overlap.ozero.test", DIRECT_DNS))
                        println("OZERO_POLICY_UNMARKED_DIRECT_DNS_OK")
                        verifyGroups(
                            object : GroupTraffic {
                                override fun route(address: String, device: String) =
                                    InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, address, device)
                                override fun query(host: String) = InstalledLinuxPolicyGroupsSmoke.query(host)
                                override fun request(address: String, host: String) =
                                    InstalledLinuxPolicyGroupsSmoke.request(address, host)
                            },
                            blockFirst,
                        )
                        val after = tunBytes()
                        check(after.first > before.first && after.second > before.second) {
                            "Policy traffic did not cross the TUN in both directions"
                        }
                        println("OZERO_POLICY_TUN_BIDIRECTIONAL_BYTES_OK")
                    }
                }
                InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies, physicalDefault = true)
            }
        }
        println("OZERO_INSTALLED_LINUX_POLICY_GROUPS_OK")
    }

    private fun tunBytes(): Pair<Long, Long> {
        val line = Files.readAllLines(Path.of("/proc/net/dev"))
            .single { it.substringBefore(':').trim() == TUN }
        val counters = line.substringAfter(':').trim().split(Regex("\\s+"))
        check(counters.size >= 16) { "Missing TUN traffic counters" }
        return counters[0].toLong() to counters[8].toLong()
    }

    internal fun verifyAndDisconnect(disconnect: () -> Boolean, stopped: () -> Boolean, exercise: () -> Unit) {
        withSmokeCleanup(
            {
                check(disconnect()) { "Group TUN cleanup failed" }
                check(stopped()) { "Group TUN did not stop" }
            },
            exercise = exercise,
        )
    }

    private fun routingConfig(blockFirst: Boolean, clients: ProcessClients): RoutingConfig {
        val sources = listOf("geosite:telegram", "geoip:telegram")
        val allowed = listOf("geosite:google", "geoip:google")
        val block = RoutingGroup(
            "block", "Block", true, RoutingGroupAction.Block, RoutingGroupSources(ruleSets = sources),
        )
        val auto = RoutingGroup("auto", "Auto", true, RoutingGroupAction.Auto, RoutingGroupSources(ruleSets = allowed))
        val direct = RoutingGroup(
            "direct", "Direct", true, RoutingGroupAction.Direct,
            RoutingGroupSources(domains = listOf("direct.ozero.test")),
        )
        val ordered = if (blockFirst) listOf(block, auto) else listOf(auto, block)
        val processRules = if (blockFirst) {
            listOf(
                RoutingGroup(
                    "process-name", "Process name", true, RoutingGroupAction.Block,
                    RoutingGroupSources(processNames = listOf(clients.namedBlocked.fileName.toString())),
                ),
                RoutingGroup(
                    "process-path", "Process path", true, RoutingGroupAction.Block,
                    RoutingGroupSources(processPaths = listOf(clients.pathBlocked.toString())),
                ),
            )
        } else {
            emptyList()
        }
        // DNS cannot evaluate process selectors. Keep the established domain-only
        // Direct DNS rule ahead of those selectors; they still precede all remaining
        // IP groups and the default action for the separate numeric process probes.
        return RoutingConfig(listOf(direct) + processRules + ordered, RoutingGroupAction.Auto, privateDirect = false)
    }

    private data class ProcessClients(
        val namedBlocked: Path,
        val namedAllowed: Path,
        val pathBlocked: Path,
        val pathAllowed: Path,
    ) {
        companion object {
            fun prepare(directory: Path): ProcessClients {
                fun copy(relative: String): Path = InstalledLinuxProcessProbe.copyClient(directory.resolve(relative))
                return ProcessClients(
                    copy("process-clients/name-denied"), copy("process-clients/name-allowed"),
                    copy("process-clients/path-denied/path-probe"), copy("process-clients/path-allowed/path-probe"),
                )
            }
        }
    }

    private fun verifyProcessSelectors(dependencies: RunDependencies, clients: ProcessClients, blocked: Boolean) {
        val ipv4 = if (blocked) "203.0.113.15" else "203.0.113.16"
        val ipv6 = if (blocked) "2001:db8::15" else "2001:db8::16"
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, ipv4, TUN)
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, ipv6, TUN)
        if (blocked) {
            // The same executable bytes and destination, different process name.
            check(InstalledLinuxProcessProbe.request(clients.namedBlocked, ipv4) == null) {
                "Process-name Block was bypassed"
            }
            check(InstalledLinuxProcessProbe.request(clients.namedAllowed, ipv4) == "policy-process-name")
            // Same basename and bytes, different real executable path.
            check(InstalledLinuxProcessProbe.request(clients.pathBlocked, ipv6) == null) {
                "Process-path Block was bypassed"
            }
            check(InstalledLinuxProcessProbe.request(clients.pathAllowed, ipv6) == "policy-process-path")
            println("OZERO_POLICY_PROCESS_NAME_PATH_BLOCK_OK")
        } else {
            // Prove both denied binaries can actually connect once the process
            // rules are absent, not just fail due to bad argv or missing libraries.
            check(InstalledLinuxProcessProbe.request(clients.namedBlocked, ipv4) == "policy-process-name-retry")
            check(InstalledLinuxProcessProbe.request(clients.pathBlocked, ipv6) == "policy-process-path-retry")
            println("OZERO_POLICY_PROCESS_NAME_PATH_AUTO_OK")
        }
    }

    private fun compileRules(bundle: BundledSingboxRuntime, cache: Path) {
        val rules = mapOf(
            "geosite-telegram" to """{"domain":["blocked.ozero.test","overlap.ozero.test"]}""",
            "geosite-google" to """{"domain":["allowed.ozero.test","overlap.ozero.test"]}""",
            "geoip-telegram" to """{"ip_cidr":["203.0.113.8/32","2001:db8::8/128"]}""",
            "geoip-google" to """{"ip_cidr":["203.0.113.7/32","203.0.113.8/32","2001:db8::7/128","2001:db8::8/128"]}""",
        )
        rules.forEach { (name, rule) ->
            val source = bundle.runtimeDirectory.resolve("$name.json")
            Files.writeString(source, """{"version":3,"rules":[$rule]}""")
            val process = ProcessBuilder(
                bundle.executable.toString(), "rule-set", "compile", "--output",
                cache.resolve("$name.srs").toString(), source.toString(),
            ).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                error("Rule-set compilation timed out: $name")
            }
            check(process.exitValue() == 0) { "Rule-set compilation failed: $name" }
        }
    }

    internal interface GroupTraffic {
        fun route(address: String, device: String)
        fun query(host: String): String
        fun request(address: String, host: String = address): String
    }

    internal fun verifyGroups(traffic: GroupTraffic, blockFirst: Boolean) {
        val order = if (blockFirst) "block-first" else "auto-first"
        println("OZERO_POLICY_GROUP_ORDER_STARTED=$order")
        for (destination in listOf("203.0.113.7", "2001:db8::7", "203.0.113.8", "2001:db8::8", "1.1.1.1")) {
            traffic.route(destination, TUN)
        }
        traffic.route("192.0.2.2", "lab0")
        traffic.route(DIRECT_DNS, TUN)
        traffic.route(DIRECT_IP, TUN)

        val overlap = traffic.query("overlap.ozero.test")
        val direct = traffic.query("direct.ozero.test")
        check(direct == DIRECT_IP) { "Direct DNS did not return the controlled real address" }
        check(traffic.request(direct, "direct.ozero.test") == "policy-direct")
        println("OZERO_POLICY_GROUP_DIRECT_OK=$order")

        if (blockFirst) {
            requireFakeIp(overlap)
            val blocked = traffic.query("blocked.ozero.test")
            requireFakeIp(blocked)
            unavailable(traffic, overlap, "overlap.ozero.test")
            unavailable(traffic, blocked, "blocked.ozero.test")
            unavailable(traffic, "203.0.113.8")
            unavailable(traffic, "2001:db8::8")
            val allowed = traffic.query("allowed.ozero.test")
            requireFakeIp(allowed)
            check(traffic.request("203.0.113.7") == "policy-ipv4")
            check(traffic.request("2001:db8::7") == "policy-ipv6")
            check(traffic.request(allowed, "allowed.ozero.test") == "policy-allowed")
        } else {
            requireFakeIp(overlap)
            check(traffic.request("203.0.113.8") == "policy-ipv4-retry")
            check(traffic.request("2001:db8::8") == "policy-ipv6-retry")
            check(traffic.request(overlap, "overlap.ozero.test") == "policy-overlap")
            // The peer closes its listener after the final marker. Routing must remain protected.
            unavailable(traffic, "203.0.113.7")
            traffic.route("203.0.113.7", TUN)
        }
        println("OZERO_POLICY_GROUP_ORDER_OK=$order")
    }

    private fun query(host: String, destination: String = "1.1.1.1"): String = DatagramSocket().use { socket ->
        socket.soTimeout = 8_000
        socket.connect(InetSocketAddress(destination, 53))
        val query = DnsMessage.query(host, 1, DNS_ID)
        socket.send(DatagramPacket(query, query.size))
        val reply = DatagramPacket(ByteArray(4096), 4096)
        socket.receive(reply)
        DnsMessage.addresses(reply.data.copyOf(reply.length), host, 1, DNS_ID).single().hostAddress
    }

    private fun requireFakeIp(address: String) {
        val bytes = java.net.InetAddress.getByName(address).address
        check(bytes.size == 4 && bytes[0] == 198.toByte() && bytes[1].toInt() in 18..19) {
            "Tunnel DNS bypassed FakeIP"
        }
    }

    private fun request(address: String, host: String = address): String = Socket(Proxy.NO_PROXY).use { socket ->
        socket.connect(InetSocketAddress(address, PORT), 4_000)
        socket.soTimeout = 4_000
        socket.getOutputStream().write(
            "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII),
        )
        readInstalledHttpMarker(socket.getInputStream())
    }

    private fun unavailable(traffic: GroupTraffic, address: String, host: String = address) {
        InstalledLinuxPolicyTunSmoke.requireUnavailable { traffic.request(address, host) }
    }
}
