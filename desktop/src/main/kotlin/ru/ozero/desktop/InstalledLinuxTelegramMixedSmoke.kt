package ru.ozero.desktop

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.Dns
import org.json.JSONObject
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetBridge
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

    // These documentation addresses are deliberately excluded by full scoped
    // TGWSS admission. They can succeed only through the separate WARP Bridge.
    private const val BRIDGE_V4 = "198.51.100.69"
    private const val BRIDGE_V6 = "2001:db8::69"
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
        val group = if (System.getenv("OZERO_INSTALLED_POLICY_TGWSS_GROUPED") ==
            "1"
        ) {
            UUID.randomUUID().toString()
        } else {
            null
        }
        BundledSingboxRuntime.extract().use { bundle ->
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("telegram-policy.json"))
            store.saveConfig(
                RoutingConfig(
                    buildList {
                        add(
                            RoutingGroup(
                                "telegram-secondary", "Telegram WSS target", true, RoutingGroupAction.engine("tgwss"),
                                RoutingGroupSources(ipCidrs = listOf("$SECONDARY_V4/32", "$SECONDARY_V6/128")),
                            ),
                        )
                        if (group != null) {
                            add(
                                RoutingGroup(
                                    "warp-bridge", "WARP Bridge target", true, RoutingGroupAction.engine("warp"),
                                    RoutingGroupSources(ipCidrs = listOf("$BRIDGE_V4/32", "$BRIDGE_V6/128")),
                                ),
                            )
                        }
                    },
                    RoutingGroupAction.Auto,
                    privateDirect = false,
                ),
            )
            val primary = SingboxDesktopProfile.parse(
                """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                    "outbounds":[{"type":"socks","tag":"peer","server":"192.0.2.2","server_port":1081}],
                    "route":{"final":"peer"}}""",
            )
            TelegramLabTarget(warpProfile, group).use { secondary ->
                DesktopPolicyRuntime(store).use { runtime ->
                    InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                        disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                        stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                    ) {
                        val outcome = runtime.connectWithOutcome(
                            bundle.createEngine(primary), primary.sourceJson, primary.upstreamHosts,
                            bypassLan = false, additionalTargetFactories = secondary.factories(),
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
                        val expectedTargets =
                            listOf("singbox", "tgwss") + if (group == null) emptyList() else listOf("warp")
                        check(runtime.snapshot().liveEngineIds == expectedTargets)
                        verifySecondary(dependencies)
                        if (group != null) {
                            verifyBridge(dependencies, secondary.warpInterface())
                        }
                        // Existing real primary DNS, IPv4/v6 and domain markers
                        // distinguish the ordinary policy path from the new target.
                        InstalledLinuxPolicyTunSmoke.verifySession(dependencies)
                        secondary.stopProxy()
                        verifySecondaryLoss(dependencies, runtime, expectedTargets)
                    }
                }
            }
        }
        println("OZERO_INSTALLED_TGWSS_SECONDARY_TRAFFIC_CLEANUP_OK")
    }

    private fun verifySecondaryLoss(
        dependencies: RunDependencies,
        runtime: DesktopPolicyRuntime,
        expectedTargets: List<String>,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (runtime.snapshot().state != DesktopVpnController.State.FAILED && System.nanoTime() < deadline) {
            Thread.sleep(20)
        }
        check(runtime.snapshot().state == DesktopVpnController.State.FAILED) {
            "The terminated secondary target did not invalidate the policy session"
        }
        check(runtime.snapshot().reservedEngineIds == expectedTargets) {
            "Failed secondary policy did not retain exact owned targets for explicit cleanup"
        }
        for (address in listOf(SECONDARY_V4, SECONDARY_V6)) {
            InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, address)
            InstalledLinuxPolicyTunSmoke.requireUnavailable { requestInstalledHttpMarker(address, PORT) }
            InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(dependencies, address)
        }
        InstalledLinuxRetainedGuardSmoke.requireProtectedDestination(
            dependencies, ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
        )
        println("OZERO_INSTALLED_TGWSS_SECONDARY_FAILURE_GUARD_OK")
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

    private fun verifyBridge(dependencies: RunDependencies, warpInterface: String) {
        // Diagnose the native Bridge's exact egress selection without
        // changing the isolated FIB or sending any external traffic.
        for (family in listOf("-4", "-6")) {
            val destination = if (family == "-4") "1.1.1.1" else "2000::"
            val lookup = dependencies.ip(family, "route", "get", destination, "oif", warpInterface)
            val routes = dependencies.ip(family, "route", "show", "table", "20300")
            println("OZERO_INSTALLED_TGWSS_BRIDGE_LOOKUP=$family exit=${lookup.exitCode} ${lookup.stdout.take(512)}")
            println("OZERO_INSTALLED_TGWSS_BRIDGE_TABLE=$family exit=${routes.exitCode} ${routes.stdout.take(2048)}")
            if (family == "-6") {
                check(lookup.exitCode == 0 && lookup.stdout.trimStart().startsWith("local 2000::")) {
                    "The bound native Bridge probe must be local, never a physical egress route"
                }
                check(
                    routes.exitCode == 0 &&
                        routes.stdout.lineSequence().any {
                            it.startsWith("default dev $warpInterface ")
                        }
                ) { "The native Bridge IPv6 default must remain pinned to its leased parent" }
                InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, "2000::", "ozero-sbox")
                println("OZERO_INSTALLED_TGWSS_BRIDGE_LOCAL_PROBE_ONLY_OK")
            }
        }
        for (address in listOf(BRIDGE_V4, BRIDGE_V6)) {
            InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, address, "ozero-sbox")
            check(requestInstalledHttpMarker(address, PORT) == WARP_MARKER) {
                "Grouped Bridge TCP traffic did not use the shared encrypted WARP peer"
            }
            verifyUdp(address)
            println("OZERO_INSTALLED_TGWSS_BRIDGE_TRAFFIC_FAMILY_OK=${if (':' in address) "IPv6" else "IPv4"}")
        }
        println("OZERO_INSTALLED_TGWSS_SHARED_WARP_BRIDGE_IPV4_IPV6_TCP_UDP_OK")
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

    private class TelegramLabTarget(
        private val profile: DesktopWarpProfile,
        private val group: String?,
    ) : AutoCloseable {
        private val warp = DesktopWarpConnection()
        private val closed = AtomicBoolean(false)
        private var proxy: TelegramWssProxy? = null

        val factory = PolicyTunTargetFactory("tgwss", this) {
            val startup = warp.connectEgressOnly(
                profile, "Isolated TGWSS WARP peer", ipv6Enabled = true, policyGroupId = group,
            ).get(60, TimeUnit.SECONDS)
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
                policyGroupId = group,
            )
        }

        fun factories(): List<PolicyTunTargetFactory> {
            val policyGroup = group ?: return listOf(factory)
            return orderLinuxTelegramPolicyFactories(
                factory,
                PolicyTunTargetFactory("warp") {
                    PolicyTunTargetBridge.fromWarp(
                        "warp", checkNotNull(warp.egressTarget()), AutoCloseable {},
                        isAlive = { !closed.get() && proxy != null && warp.egressTarget()?.ready == true },
                        exitSignal = checkNotNull(proxy?.exitSignal()),
                        policyGroupId = policyGroup,
                    )
                },
                emptyList(),
            )
        }

        fun warpInterface(): String = checkNotNull(warp.egressTarget()).interfaceName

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
