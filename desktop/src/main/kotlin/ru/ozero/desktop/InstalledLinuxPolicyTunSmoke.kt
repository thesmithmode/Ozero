package ru.ozero.desktop

import java.io.IOException
import java.net.ConnectException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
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
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

/** Only for the private two-namespace Debian package lab. Never runs as part of normal connection startup. */
internal object InstalledLinuxPolicyTunSmoke {
    private const val PEER = "192.0.2.2"
    private const val PEER_PORT = 1081
    private const val IPV4 = "203.0.113.7"
    private const val IPV6 = "2001:db8::7"
    private const val DNS = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS
    private const val SERVICE_PORT = 18080
    private const val DOMAIN = "ozero.test"

    fun requireIsolatedLab(dependencies: RunDependencies) {
        check(dependencies.osName.startsWith("Linux") && dependencies.helperAvailable)
        val namespace = Path.of("/run/ozero-policy-lab/client-netns")
        check(Files.getOwner(namespace).name == "root" && !Files.isWritable(namespace))
        check(Files.readString(namespace).trim() == Files.readSymbolicLink(Path.of("/proc/self/ns/net")).toString()) {
            "The policy smoke is outside its isolated client network namespace"
        }
        check(Files.readAllLines(Path.of("/etc/resolv.conf")).first() == "nameserver 127.0.0.53")
        validateLinks(dependencies.output("-o", "link", "show"))
        check(dependencies.output("-4", "-o", "addr", "show", "dev", "lab0").contains("inet 192.0.2.1/30 "))
        requireRoute(dependencies, PEER, "lab0")
        for (destination in listOf(IPV4, IPV6, DNS)) {
            check(dependencies.ip("route", "get", destination).exitCode != 0) {
                "Unexpected pre-existing route to $destination"
            }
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

    private fun requireRoute(dependencies: RunDependencies, destination: String, device: String) {
        val family = if (':' in destination) "-6" else "-4"
        val route = dependencies.output(family, "route", "get", destination)
        check(route.split(Regex("\\s+")).zipWithNext().contains("dev" to device)) {
            "$destination is not routed through $device"
        }
    }

    fun exercise(dependencies: RunDependencies) {
        val profile = SingboxDesktopProfile.parse(
            """
            {
              "inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
              "outbounds":[{"type":"socks","tag":"peer","server":"$PEER","server_port":$PEER_PORT}],
              "route":{"final":"peer"}
            }
            """.trimIndent(),
        )
        BundledSingboxRuntime.extract().use { bundle ->
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("lab-policy.json"))
            DesktopPolicyRuntime(store).use { runtime ->
                val outcome = runtime.connectWithOutcome(
                    bundle.createEngine(profile),
                    profile.sourceJson,
                    profile.upstreamHosts,
                    bypassLan = false,
                    ipv6Enabled = true,
                    dnsServerAddress = DNS,
                ).get(100, TimeUnit.SECONDS)
                check(outcome == DesktopProxyConnection.StartOutcome.Started) { "Policy TUN failed: $outcome" }
                check(runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED)
                verifySession(dependencies)
                check(runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED) {
                    "A failed data path must not be reported as verified"
                }
                check(runtime.disconnect().get(60, TimeUnit.SECONDS)) { "Policy TUN cleanup failed" }
                check(runtime.snapshot().state == DesktopVpnController.State.STOPPED)
            }
        }
    }

    private fun verifySession(dependencies: RunDependencies) {
        requireRoute(dependencies, PEER, "lab0")
        for (destination in listOf(IPV4, IPV6, DNS)) {
            requireRoute(dependencies, destination, RoutePlan.SINGBOX_LINUX_INTERFACE)
        }
        val fakeIp = queryFakeIp()
        val resolved = InetAddress.getAllByName(DOMAIN).map { it.hostAddress }
        check(fakeIp in resolved) { "System resolution did not return the policy DNS answer" }
        requireRoute(dependencies, fakeIp, RoutePlan.SINGBOX_LINUX_INTERFACE)
        println("OZERO_POLICY_DNS_UDP_AND_SYSTEM_OK")
        check(requestInstalledHttpMarker(IPV4, SERVICE_PORT) == "policy-ipv4")
        check(requestInstalledHttpMarker(IPV6, SERVICE_PORT) == "policy-ipv6")
        check(requestInstalledHttpMarker(fakeIp, SERVICE_PORT) == "policy-domain")
        // The peer has closed its listener before returning the final marker.
        try {
            Socket(Proxy.NO_PROXY).use { it.connect(InetSocketAddress(PEER, PEER_PORT), 2_000) }
            error("The controlled upstream is still accepting connections")
        } catch (_: ConnectException) {
            // Expected refusal on an otherwise reachable veth peer.
        }
        requireRoute(dependencies, PEER, "lab0")
        requireRoute(dependencies, IPV4, RoutePlan.SINGBOX_LINUX_INTERFACE)
        requireUnavailable { requestInstalledHttpMarker(IPV4, SERVICE_PORT) }
        requireRoute(dependencies, IPV4, RoutePlan.SINGBOX_LINUX_INTERFACE)
        println("OZERO_POLICY_UPSTREAM_LOSS_CONFIRMED")
    }

    internal fun requireUnavailable(request: () -> String) {
        try {
            request()
        } catch (_: IOException) {
            return
        }
        error("Policy traffic succeeded after upstream shutdown")
    }

    private fun queryFakeIp(): String = DatagramSocket().use { socket ->
        socket.soTimeout = 8_000
        socket.connect(InetSocketAddress(DNS, InstalledDnsProbe.PORT))
        val query = InstalledDnsProbe.query.copyOfRange(2, InstalledDnsProbe.query.size)
        socket.send(DatagramPacket(query, query.size))
        val packet = DatagramPacket(ByteArray(512), 512)
        socket.receive(packet)
        parseFakeIp(packet.data.copyOf(packet.length))
    }

    internal fun parseFakeIp(reply: ByteArray): String {
        val query = InstalledDnsProbe.query.drop(2)
        check(reply.size >= query.size + 16 && reply.take(2) == query.take(2))
        check(reply[2].toInt() and 0x82 == 0x80 && reply[3].toInt() and 15 == 0)
        check(reply.slice(4..7) == listOf<Byte>(0, 1, 0, 1))
        check(reply.drop(12).take(query.size - 12) == query.drop(12))
        val answer = reply.drop(query.size)
        check(answer.take(6) == listOf<Byte>(-64, 12, 0, 1, 0, 1) && answer.slice(10..11) == listOf<Byte>(0, 4))
        val address = answer.slice(12..15).toByteArray()
        check(address[0] == 198.toByte() && address[1].toInt() in 18..19) { "DNS bypassed policy FakeIP" }
        return InetAddress.getByAddress(address).hostAddress
    }
}
