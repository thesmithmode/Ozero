package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Dns
import org.json.JSONObject
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.tgwss.TelegramWssProxy
import ru.ozero.desktop.engines.warp.DesktopWarpConnection
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources

/** Controlled installed WARP fallback and secondary policy only, not live Telegram WSS certification. */
internal object InstalledLinuxTelegramMixedSmoke {
    private const val SECONDARY_V4 = "93.184.216.34"
    private const val SECONDARY_V6 = "2606:4700:4700::1111"
    private const val PORT = 18080
    private const val WARP_MARKER = "tg-warp"

    fun exercise(dependencies: RunDependencies) {
        // The caller has already checked the root-owned private lab marker and
        // namespace. Keep the synthetic credentials off argv and diagnostics.
        val profileFile = Path.of("/run/ozero-policy-lab/tgwss-profile.conf")
        check(
            Files.isRegularFile(profileFile) &&
                !Files.isSymbolicLink(profileFile) &&
                Files.size(profileFile) <= 65_536
        )
        val warpProfile = (DesktopWarpProfile.parse(Files.readString(profileFile)) as? DesktopWarpProfileResult.Parsed)
            ?.profile ?: error("Invalid synthetic installed WARP profile")
        check(requestInstalledHttpMarker(SECONDARY_V4, PORT) == "tg-physical") {
            "The isolated physical decoy was not observable"
        }
        BundledSingboxRuntime.extract().use { bundle ->
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("telegram-policy.json"))
            store.saveConfig(
                RoutingConfig(
                    listOf(
                        RoutingGroup(
                            "telegram-secondary", "Telegram WSS target", true, RoutingGroupAction.engine("tgwss"),
                            RoutingGroupSources(ipCidrs = listOf("$SECONDARY_V4/32", "$SECONDARY_V6/128")),
                        ),
                    ),
                    RoutingGroupAction.Auto,
                    privateDirect = false,
                ),
            )
            val primary = SingboxDesktopProfile.parse(
                """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                    "outbounds":[{"type":"socks","tag":"peer","server":"192.0.2.2","server_port":1081}],
                    "route":{"final":"peer"}}""",
            )
            TelegramLabTarget(warpProfile).use { secondary ->
                DesktopPolicyRuntime(store).use { runtime ->
                    InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                        disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                        stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                    ) {
                        val outcome = runtime.connectWithOutcome(
                            bundle.createEngine(primary), primary.sourceJson, primary.upstreamHosts,
                            bypassLan = false, additionalTargetFactories = listOf(secondary.factory),
                            ipv6Enabled = true,
                        ).get(100, TimeUnit.SECONDS)
                        if (outcome is DesktopProxyConnection.StartOutcome.Failed) {
                            val cause = outcome.failure
                            val origin = cause?.stackTrace?.firstOrNull()
                            println(
                                "OZERO_INSTALLED_TGWSS_START_CAUSE=" +
                                    "${cause?.javaClass?.simpleName}:${origin?.fileName}:${origin?.lineNumber}"
                            )
                        }
                        check(outcome == DesktopProxyConnection.StartOutcome.Started) {
                            "Installed secondary Telegram policy failed: $outcome"
                        }
                        check(runtime.snapshot().liveEngineIds == listOf("singbox", "tgwss"))
                        verifySecondary(dependencies)
                        // Existing real primary DNS, IPv4/v6 and domain markers
                        // distinguish the ordinary policy path from the new target.
                        InstalledLinuxPolicyTunSmoke.verifySession(dependencies)
                        secondary.stopProxy()
                        InstalledLinuxPolicyTunSmoke.requireUnavailable {
                            requestInstalledHttpMarker(SECONDARY_V4, PORT)
                        }
                        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, SECONDARY_V4, "ozero-sbox")
                        println("OZERO_INSTALLED_TGWSS_SECONDARY_FAILURE_GUARD_OK")
                    }
                }
            }
        }
        println("OZERO_INSTALLED_TGWSS_SECONDARY_TRAFFIC_CLEANUP_OK")
    }

    private fun verifySecondary(dependencies: RunDependencies) {
        for (address in listOf(SECONDARY_V4, SECONDARY_V6)) {
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, address, "ozero-sbox")
            check(requestInstalledHttpMarker(address, PORT) == WARP_MARKER) {
                "Secondary TCP traffic did not use the encrypted local WARP peer"
            }
            verifyUdp(address)
        }
        println("OZERO_INSTALLED_TGWSS_SECONDARY_IPV4_IPV6_TCP_UDP_OK")
    }

    private fun verifyUdp(address: String) = DatagramSocket().use { socket ->
        socket.soTimeout = 6_000
        socket.connect(InetSocketAddress(address, PORT))
        val payload = "telegram-udp".toByteArray(Charsets.US_ASCII)
        socket.send(DatagramPacket(payload, payload.size))
        val reply = DatagramPacket(ByteArray(128), 128)
        socket.receive(reply)
        check(reply.data.copyOf(reply.length).toString(Charsets.US_ASCII) == "$WARP_MARKER:telegram-udp")
    }

    private class TelegramLabTarget(private val profile: DesktopWarpProfile) : AutoCloseable {
        private val warp = DesktopWarpConnection()
        private val closed = AtomicBoolean(false)
        private var proxy: TelegramWssProxy? = null

        val factory = PolicyTunTargetFactory("tgwss", this) {
            val startup = warp.connectEgressOnly(profile, "Isolated TGWSS WARP peer", ipv6Enabled = true)
                .get(60, TimeUnit.SECONDS)
            check(startup == DesktopWarpConnection.StartupAttemptResult.Active) {
                "The isolated WARP egress start returned $startup"
            }
            println("OZERO_INSTALLED_TGWSS_WARP_EGRESS_READY")
            val target = checkNotNull(warp.egressTarget()) { "The isolated WARP parent has no egress identity" }
            val fallback = JSONObject(warp.createTelegramWssEngineConfig("{}", fullLinuxFallback = true))
            check(warp.fullLinuxFallbackIpv6Available()) {
                "The full scoped WARP relay did not admit the dual-stack leased address families"
            }
            println("OZERO_INSTALLED_TGWSS_WARP_FULL_RELAY_READY")
            // Numeric non-Telegram addresses exercise the full fallback using
            // the actual WARP routed SOCKS server and authenticated connector.
            // There is deliberately no actual external WSS/DNS resolution.
            val relay = TelegramWssProxy(
                warpPort = fallback.getInt("warpSocksPort"),
                warpUsername = fallback.getString("warpSocksUsername"),
                warpPassword = fallback.getString("warpSocksPassword"),
                dns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> =
                        throw UnknownHostException("The installed TGWSS lab admits numeric targets only")
                },
                protectSocket = { false },
            ).also { proxy = it }
            val port = relay.start()
            println("OZERO_INSTALLED_TGWSS_JVM_LISTENER_READY")
            LinuxTelegramWssPolicyTarget(
                port, target, supportsIpv6 = true, owner = this,
                isAlive = { !closed.get() && proxy != null && warp.egressTarget()?.ready == true },
                exit = checkNotNull(relay.exitSignal()),
            )
        }

        fun stopProxy() {
            proxy?.close()
            proxy = null
        }

        override fun close() {
            stopProxy()
            check(warp.stopAndClose()) { "Installed Telegram WARP cleanup remained pending" }
            closed.set(true)
        }
    }
}
