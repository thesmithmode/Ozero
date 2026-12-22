package ru.ozero.desktop

import java.io.IOException
import java.io.UncheckedIOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan

/** Proves that an existing physical IPv6 path is blocked while IPv6 is disabled. */
internal object InstalledLinuxIpv6BlockSmoke {
    private const val PEER = "192.0.2.2"
    private const val IPV4 = "203.0.113.7"
    private const val IPV6 = "2001:db8::7"
    private const val SERVICE_PORT = 18080
    private const val WITNESS_PORT = 18081
    private const val UDP_PORT = 18082
    private const val IPV6_MARKER = "physical-ipv6"

    fun requirePrivateLab(dependencies: RunDependencies) {
        check(dependencies.osName.startsWith("Linux") && dependencies.helperAvailable)
        val files = dependencies.labFiles
        check(files.markerOwner == "root" && !files.markerWritable)
        check(files.markedNamespace.trim() == files.currentNamespace)
        InstalledLinuxPolicyTunSmoke.requireLabResolver(files.resolverLines)
        val links = dependencies.ip("-o", "link", "show")
        check(links.exitCode == 0)
        InstalledLinuxPolicyTunSmoke.validateLinks(links.stdout)
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, PEER, "lab0")
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, IPV6, "lab0")
    }

    fun exercise(dependencies: RunDependencies) {
        val profile = SingboxDesktopProfile.parse(
            """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                "outbounds":[{"type":"socks","tag":"peer","server":"$PEER","server_port":1081}],
                "route":{"final":"peer"}}""",
        )
        BundledSingboxRuntime.extract().use { bundle ->
            val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                bundle.runtimeDirectory.resolve("ipv6-block.json"),
            )
            DesktopPolicyRuntime(store).use { runtime ->
                check(witnessCount() == 0) { "Unexpected traffic reached the IPv6 witness" }
                var accepted = 0
                repeat(2) {
                    requirePhysicalPath(dependencies)
                    check(request(IPV6, SERVICE_PORT) == IPV6_MARKER) { "Physical IPv6 baseline failed" }
                    accepted++
                    check(udpRequest()) { "Physical IPv6 UDP baseline failed" }
                    accepted++
                    check(witnessCount() == accepted) { "IPv6 baseline did not reach the witness" }

                    val outcome = runtime.connectWithOutcome(
                        bundle.createEngine(profile), profile.sourceJson, profile.upstreamHosts,
                        bypassLan = false, ipv6Enabled = false,
                    ).get(100, TimeUnit.SECONDS)
                    check(outcome == DesktopProxyConnection.StartOutcome.Started) {
                        "IPv6-off policy failed: $outcome"
                    }
                    try {
                        check(runtime.snapshot().state == DesktopVpnController.State.ACTIVE_UNVERIFIED)
                        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, IPV4, RoutePlan.SINGBOX_LINUX_INTERFACE)
                        check(request(IPV4, SERVICE_PORT) == "policy-ipv4") { "IPv4 tunnel traffic failed" }
                        check(dependencies.ip("-6", "route", "get", IPV6).exitCode != 0) {
                            "IPv6 still has a route while disabled"
                        }
                        requireBlocked()
                        check(!udpRequest()) { "IPv6 UDP succeeded while disabled" }
                        check(witnessCount() == accepted) { "IPv6 traffic reached the physical witness" }
                    } finally {
                        check(runtime.disconnect().get(60, TimeUnit.SECONDS)) { "IPv6-off policy cleanup failed" }
                    }
                    check(runtime.snapshot().state == DesktopVpnController.State.STOPPED)
                    requirePhysicalPath(dependencies)
                    check(request(IPV6, SERVICE_PORT) == IPV6_MARKER) { "Physical IPv6 was not restored" }
                    accepted++
                    check(udpRequest()) { "Physical IPv6 UDP was not restored" }
                    accepted++
                    check(witnessCount() == accepted) { "Restored IPv6 did not reach the witness" }
                }
            }
        }
    }

    private fun requirePhysicalPath(dependencies: RunDependencies) {
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, IPV6, "lab0")
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, PEER, "lab0")
    }

    private fun witnessCount(): Int = request(PEER, WITNESS_PORT).toInt()

    private fun requireBlocked() {
        Socket(Proxy.NO_PROXY).use { socket ->
            try {
                socket.connect(InetSocketAddress(IPV6, SERVICE_PORT), 3_000)
            } catch (_: IOException) {
                return
            }
            error("IPv6 connected while disabled")
        }
    }

    private fun udpRequest(): Boolean = udpProbe {
        DatagramSocket().use { socket ->
            socket.soTimeout = 2_000
            val challenge = "ipv6-udp-witness".toByteArray(StandardCharsets.US_ASCII)
            val address = InetAddress.getByName(IPV6)
            socket.connect(address, UDP_PORT)
            socket.send(DatagramPacket(challenge, challenge.size))
            val reply = DatagramPacket(ByteArray(128), 128)
            socket.receive(reply)
            check(reply.data.copyOf(reply.length).contentEquals(challenge)) { "Invalid IPv6 UDP witness" }
            true
        }
    }

    internal fun udpProbe(probe: () -> Boolean): Boolean = try {
        probe()
    } catch (_: IOException) {
        false
    } catch (_: UncheckedIOException) {
        false
    }

    private fun request(address: String, port: Int): String = Socket(Proxy.NO_PROXY).use { socket ->
        socket.connect(InetSocketAddress(address, port), 8_000)
        socket.soTimeout = 8_000
        socket.getOutputStream().write(
            "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: ozero.test\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII),
        )
        readInstalledHttpMarker(socket.getInputStream())
    }
}
