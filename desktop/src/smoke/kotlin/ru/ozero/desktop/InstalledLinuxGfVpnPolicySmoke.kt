package ru.ozero.desktop

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.SingboxDesktopProfile
import ru.ozero.desktop.engines.singbox.createDesktopSingboxAutomaticPlan
import ru.ozero.desktop.engines.warp.WarpSocksSocketFactory
import ru.ozero.desktop.settings.DesktopGfVpnStartPlan
import ru.ozero.desktop.settings.DesktopRoutingPolicyStore
import ru.ozero.desktop.settings.DesktopSubscriptionGroup
import ru.ozero.desktop.settings.DesktopSubscriptionProfile
import ru.ozero.desktop.settings.DesktopSubscriptionStore
import ru.ozero.desktop.vpn.core.DesktopProxyConnection
import ru.ozero.desktop.vpn.core.DesktopVpnController
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.singboxconfig.ConfigBuilder
import ru.ozero.singboxfmt.VLESSBean

/** Only runs in the root-owned isolated Debian policy lab; both egresses use packaged engines. */
internal object InstalledLinuxGfVpnPolicySmoke {
    private const val PEER = "192.0.2.2"
    private const val GF_PEER = "10.253.164.2"
    private const val PRIMARY = "203.0.113.7"
    private const val SECONDARY = "203.0.113.14"
    private const val UNUSED_CANDIDATE = "198.51.100.7"
    private const val MARKER = "policy-gfvpn"
    private const val PORT = 18080
    private const val FIXTURE = "vless://b831381d-6324-4d53-ad4f-8cda48b30811@10.253.164.2:1082?type=tcp&security=none"

    fun exercise(dependencies: RunDependencies) {
        BundledSingboxRuntime.extract().use { bundle ->
            val store = DesktopRoutingPolicyStore(bundle.runtimeDirectory.resolve("gfvpn-policy.json"))
            val primaryClient = InstalledLinuxProcessProbe.copyClient(
                bundle.runtimeDirectory.resolve("process-clients/primary-only")
            )
            store.saveConfig(
                RoutingConfig(
                    listOf(
                        RoutingGroup(
                            "primary-process", "Primary process", true, RoutingGroupAction.engine("singbox"),
                            RoutingGroupSources(processNames = listOf(primaryClient.fileName.toString())),
                        ),
                        RoutingGroup(
                            "gf-secondary", "gfVPN target", true, RoutingGroupAction.engine(GFVPN_ENGINE_ID),
                            RoutingGroupSources(ipCidrs = listOf("$SECONDARY/32")),
                        )
                    ),
                    RoutingGroupAction.Auto,
                    privateDirect = false,
                )
            )
            val profile = SingboxDesktopProfile.parse(
                """{"inbounds":[{"type":"socks","tag":"in","listen":"127.0.0.1","listen_port":1080}],
                    "outbounds":[{"type":"socks","tag":"peer","server":"$PEER","server_port":1081}],
                    "route":{"final":"peer"}}""",
            )
            val secondary = gfVpnPolicyTargetFactory(prepare = {
                DesktopGfVpnStartPlan(
                    createEngine = {
                        GfVpnV2Runtime.bundled().createEngine(
                            ipv4Hosts = mapOf(GF_PEER to listOf(GF_PEER)),
                            trafficProbe = { port, credentials ->
                                // A real authenticated SOCKS request through the packaged Xray peer,
                                // not an assumed readiness result or a connection to the Internet.
                                WarpSocksSocketFactory(port, credentials.username, credentials.password)
                                    .createSocket(SECONDARY, PORT).use { request(it, SECONDARY) == MARKER }
                            },
                        )
                    },
                    configJson = GfVpnV2Engine.configJson(listOf(FIXTURE), "auto"),
                    // A real subscription may contain more than the routing target's 128-host cap.
                    // Keep all candidates admissible for startup, but only the actual connected
                    // endpoint may get an underlay bypass route.
                    upstreamHosts = listOf(GF_PEER) + (1..130).map { "198.51.100.$it" },
                )
            })
            DesktopPolicyRuntime(store).use { runtime ->
                InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                    disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                    stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                ) {
                    val outcome = runtime.connectWithOutcome(
                        bundle.createEngine(profile), profile.sourceJson, profile.upstreamHosts,
                        bypassLan = false,
                        additionalTargetFactories = listOf(secondary),
                        ipv6Enabled = true,
                    ).get(100, TimeUnit.SECONDS)
                    check(outcome == DesktopProxyConnection.StartOutcome.Started) {
                        "Mixed egress policy failed: $outcome"
                    }
                    check(runtime.snapshot().liveEngineIds == listOf("singbox", GFVPN_ENGINE_ID))
                    // gfVPN has no validated IPv6 capability, so the existing policy conservatively
                    // blocks IPv6 for this mixed session instead of allowing an unprotected path.
                    check(runtime.currentPolicySession?.ipv4Only == true)
                    for (address in listOf(PRIMARY, SECONDARY, UNUSED_CANDIDATE)) {
                        InstalledLinuxPolicyTunSmoke.requireRoute(
                            dependencies, address, RoutePlan.SINGBOX_LINUX_INTERFACE,
                        )
                    }
                    InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, PEER, "lab0")
                    InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, GF_PEER, "lab0")
                    check(request(SECONDARY) == MARKER)
                    // The same destination is sent to a different native target solely by
                    // the earlier process-name rule. Both peer markers are required.
                    check(InstalledLinuxProcessProbe.request(primaryClient, SECONDARY) == "policy-primary-process")
                    println("OZERO_POLICY_PROCESS_ENGINE_PRECEDENCE_OK")
                    check(request(PRIMARY) == "policy-primary")
                    InstalledLinuxPolicyTunSmoke.requireUnavailable { request("2001:db8::7") }
                    println("OZERO_GFVPN_SECONDARY_TRAFFIC_OK")
                    awaitExternalHttpsProbe()
                }
            }
            verifyAutomaticSelection(bundle)
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies, physicalDefault = true)
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, GF_PEER, "lab0")
        println("OZERO_GFVPN_SECONDARY_CLEANUP_OK")
    }

    // The caller has already validated the root-owned namespace marker. This fixed
    // rendezvous is enabled only by the installed-package HTTPS lab, never by normal startup.
    private fun awaitExternalHttpsProbe() {
        if (System.getenv("OZERO_INSTALLED_GFVPN_HTTPS_LAB") != "1") return
        val directory = Path.of("/run/ozero-policy-lab/https-control")
        check(Files.isDirectory(directory))
        Files.writeString(directory.resolve("ready"), "ready")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(75)
        val result = directory.resolve("result")
        while (!Files.exists(result)) {
            check(System.nanoTime() < deadline) { "gfVPN HTTPS lab timed out" }
            Thread.sleep(100)
        }
        check(Files.readString(result) == "ok") { "gfVPN HTTPS lab failed" }
    }

    /**
     * A dead first candidate and a live VLESS peer exercise the production desktop Auto
     * builder and exact bundled native URLTest. Only the probe URL/interval are replaced
     * in the isolated lab, so this test never contacts Google's service.
     */
    private fun verifyAutomaticSelection(bundle: BundledSingboxRuntime) {
        val groupId = DesktopSubscriptionStore.newGroupId()
        val profiles = listOf(1083, 1082).map { port ->
            val bean = VLESSBean().apply {
                serverAddress = GF_PEER
                serverPort = port
                uuid = "b831381d-6324-4d53-ad4f-8cda48b30811"
                type = "tcp"
                security = "none"
            }
            val config = ConfigBuilder.buildProfileChainProxyConfig(bean, emptyList(), 10818, ipv6Enabled = false)
            DesktopSubscriptionProfile(DesktopSubscriptionStore.profileId(groupId, config), "Lab $port", config)
        }
        val group = DesktopSubscriptionGroup(groupId, "Lab", "https://lab.invalid", profiles = profiles)
        val plan = createDesktopSingboxAutomaticPlan(listOf(group), emptyList(), false)
        check(plan.candidateCount == 2)
        val config = JSONObject(plan.profile.sourceJson)
        val auto = config.getJSONArray("outbounds").getJSONObject(0)
        check(auto.getString("type") == "urltest")
        auto.put("url", "http://$SECONDARY:$PORT/ozero-auto-probe").put("interval", "2s").put("tolerance", 0)
        val profile = SingboxDesktopProfile.parse(config.toString())
        bundle.createEngine(profile).start(profile.sourceJson).use { session ->
            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress(session.host, session.port))
            awaitAutomaticEgress(proxy)
        }
        println("OZERO_SINGBOX_AUTOMATIC_EGRESS_OK")
    }

    private fun awaitAutomaticEgress(proxy: Proxy) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            try {
                check(requestAutomaticMarker(proxy) == "policy-auto")
                return
            } catch (failure: ProtocolException) {
                throw failure
            } catch (failure: IOException) {
                if (System.nanoTime() >= deadline) throw failure
                Thread.sleep(250)
            }
        }
    }

    private fun requestAutomaticMarker(proxy: Proxy): String = Socket(proxy).use { socket ->
        socket.connect(InetSocketAddress(SECONDARY, PORT), 2_000)
        socket.soTimeout = 3_000
        socket.getOutputStream().write(
            "GET /ozero-auto-data HTTP/1.1\r\nHost: $SECONDARY\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII),
        )
        readInstalledHttpMarker(socket.getInputStream())
    }

    private fun request(address: String): String = Socket(Proxy.NO_PROXY).use { socket ->
        socket.connect(InetSocketAddress(address, PORT), 4_000)
        request(socket, address)
    }

    private fun request(socket: Socket, address: String): String {
        socket.soTimeout = 4_000
        socket.getOutputStream().write(
            "GET /ozero-vpn-smoke HTTP/1.1\r\nHost: $address\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.US_ASCII),
        )
        return readInstalledHttpMarker(socket.getInputStream())
    }
}
