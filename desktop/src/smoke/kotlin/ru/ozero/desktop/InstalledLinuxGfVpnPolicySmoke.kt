package ru.ozero.desktop

import java.io.IOException
import java.net.InetSocketAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.Socket
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject
import ru.ozero.desktop.InstalledLinuxVpnLifecycleSmoke.RunDependencies
import ru.ozero.desktop.engines.gfvpn.GfVpnPublicSource
import ru.ozero.desktop.engines.gfvpn.GfVpnSubscriptionSource
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Catalog
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Engine
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Runtime
import ru.ozero.desktop.engines.gfvpn.GfVpnV2Settings
import ru.ozero.desktop.engines.singbox.BundledSingboxRuntime
import ru.ozero.desktop.engines.singbox.DesktopPolicyRuntime
import ru.ozero.desktop.engines.singbox.PolicyTunTargetFactory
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

private fun readGfVpnFixtureUuid(): String {
    val path = Path.of("/run/ozero-policy-lab/gfvpn-fixture-id")
    require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == 36L) {
        "Missing isolated gfVPN fixture identity."
    }
    val identity = Files.readString(path, Charsets.US_ASCII)
    val parsed = runCatching { UUID.fromString(identity) }.getOrNull()
    require(parsed != null && parsed.version() == 4 && parsed.variant() == 2 && parsed.toString() == identity) {
        "Invalid isolated gfVPN fixture identity."
    }
    return identity
}

/** Only runs in the root-owned isolated Debian policy lab; both egresses use packaged engines. */
internal object InstalledLinuxGfVpnPolicySmoke {
    private const val PEER = "192.0.2.2"
    private const val GF_PEER = "10.253.164.2"
    private const val PRIMARY = "203.0.113.7"
    private const val SECONDARY = "203.0.113.14"
    private const val UNUSED_CANDIDATE = "198.51.100.7"
    private const val MARKER = "policy-gfvpn"
    private const val PORT = 18080
    private val fixtureUuid by lazy(::readGfVpnFixtureUuid)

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
            val vmessFixture = System.getenv("OZERO_INSTALLED_GFVPN_VMESS_FIXTURE") == "1"
            val secondary = fixtureTarget(vmessFixture)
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
                    if (vmessFixture) println("OZERO_GFVPN_VMESS_WS_TLS_FIXTURE_OK")
                    awaitInstalledHttpsProbe("OZERO_INSTALLED_GFVPN_HTTPS_LAB", "https-control", "gfVPN")
                }
            }
            verifyAutomaticSelection(bundle)
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies, physicalDefault = true)
        InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, GF_PEER, "lab0")
        println("OZERO_GFVPN_SECONDARY_CLEANUP_OK")
    }

    private fun fixtureTarget(
        vmessFixture: Boolean,
        trojanFixture: Boolean = false,
        hysteriaFixture: Boolean = false,
    ): PolicyTunTargetFactory {
        require(listOf(vmessFixture, trojanFixture, hysteriaFixture).count { it } <= 1)
        val fixture = when {
            hysteriaFixture -> hysteriaSubscription()
            trojanFixture -> trojanSubscription()
            vmessFixture -> vmessSubscription()
            else -> "vless://$fixtureUuid@$GF_PEER:1082?type=tcp&security=none"
        }
        return gfVpnPolicyTargetFactory(prepare = {
            DesktopGfVpnStartPlan(
                createEngine = {
                    GfVpnV2Runtime.bundled().createEngine(
                        ipv4Hosts = mapOf(GF_PEER to listOf(GF_PEER), "origin.fixture.test" to listOf(GF_PEER)),
                        processStarter = { builder ->
                            if (hysteriaFixture) {
                                installHysteriaFixtureTrust(builder)
                            } else if (vmessFixture || trojanFixture) {
                                installFixtureTrust(builder, trojanFixture)
                            }
                            GfVpnV2Runtime.startParentBound(builder)
                        },
                        trafficProbe = { port, credentials ->
                            // A real authenticated SOCKS request through the packaged Xray peer.
                            WarpSocksSocketFactory(port, credentials.username, credentials.password)
                                .createSocket(SECONDARY, PORT).use { request(it, SECONDARY) == MARKER }
                        },
                    )
                },
                configJson = GfVpnV2Engine.configJson(listOf(fixture), "auto"),
                // Only the selected connected endpoint may get an underlay bypass route.
                upstreamHosts = listOf(GF_PEER) + (1..130).map { "198.51.100.$it" },
            )
        })
    }

    fun exerciseSingle(dependencies: RunDependencies) {
        val trojan = System.getenv("OZERO_INSTALLED_GFVPN_TROJAN_FIXTURE") == "1"
        val hysteria = System.getenv("OZERO_INSTALLED_GFVPN_HYSTERIA_FIXTURE") == "1"
        val vmess = System.getenv("OZERO_INSTALLED_GFVPN_VMESS_FIXTURE") == "1"
        check(listOf(trojan, hysteria, vmess).count { it } == 1)
        val transport = when {
            hysteria -> "HYSTERIA2"
            trojan -> "TROJAN"
            else -> "VMESS"
        }
        BundledSingboxRuntime.extract().use { bundle ->
            val store = InstalledLinuxPolicyTunSmoke.createLabPolicyStore(
                bundle.runtimeDirectory.resolve("gfvpn-single-policy.json"),
            )
            DesktopPolicyRuntime(store).use { runtime ->
                InstalledLinuxPolicyGroupsSmoke.verifyAndDisconnect(
                    disconnect = { runtime.disconnect().get(60, TimeUnit.SECONDS) },
                    stopped = { runtime.snapshot().state == DesktopVpnController.State.STOPPED },
                ) {
                    val outcome = runtime.startTargets(
                        emptyList(), bypassLan = false,
                        targetFactories = listOf(fixtureTarget(vmess, trojan, hysteria)),
                        activeEngineId = GFVPN_ENGINE_ID, ipv6Enabled = false,
                    ).get(100, TimeUnit.SECONDS)
                    check(outcome == DesktopProxyConnection.StartOutcome.Started)
                    check(runtime.snapshot().liveEngineIds == listOf(GFVPN_ENGINE_ID))
                    InstalledLinuxPolicyTunSmoke.requireRoute(
                        dependencies, SECONDARY, RoutePlan.SINGBOX_LINUX_INTERFACE,
                    )
                    InstalledLinuxPolicyTunSmoke.requireRoute(dependencies, GF_PEER, "lab0")
                    check(request(SECONDARY) == MARKER)
                    println("OZERO_GFVPN_SINGLE_${transport}_FIXTURE_TRAFFIC_OK")
                    awaitInstalledHttpsProbe("OZERO_INSTALLED_GFVPN_HTTPS_LAB", "https-control", "gfVPN")
                }
            }
        }
        InstalledLinuxPolicyTunSmoke.requireLabNetwork(dependencies, physicalDefault = true)
        println("OZERO_GFVPN_SINGLE_${transport}_FIXTURE_CLEANUP_OK")
    }

    private fun hysteriaSubscription(): String = catalogFixture(
        "hy2://fixture-password@origin.fixture.test:1086?sni=tls.fixture.test#Fixture",
    )

    private fun trojanSubscription(): String = catalogFixture(
        "trojan://fixture-password@origin.fixture.test:1085?security=tls&sni=tls.fixture.test#Fixture",
    )

    private fun vmessSubscription(): String {
        val entry = JSONObject().put("v", "2").put("ps", "Fixture").put("add", "origin.fixture.test")
            .put("port", "1084").put("id", fixtureUuid).put("aid", "0")
            .put("net", "ws").put("type", "none").put("host", "ws.fixture.test")
            .put("path", "/vmess-fixture").put("tls", "tls").put("sni", "tls.fixture.test")
        val link = "vmess://" + Base64.getEncoder().encodeToString(entry.toString().toByteArray())
        return catalogFixture(link)
    }

    private fun catalogFixture(link: String): String {
        val body = Base64.getEncoder().encodeToString(link.toByteArray())
        val url = GfVpnPublicSource.CYBERPORTAL_ORIGIN + "/CP-001"
        val catalog = GfVpnV2Catalog(GfVpnSubscriptionSource { _, _ -> body })
        val refreshed = catalog.refresh(GfVpnV2Settings(subscriptionUrls = listOf(url)), 42)
        check(refreshed.errors.isEmpty())
        return catalog.startNodes(refreshed.settings).single().link
    }

    private fun installHysteriaFixtureTrust(builder: ProcessBuilder) {
        val ca = Path.of("/run/ozero-policy-lab/vmess-fixture/ca.pem")
        check(Files.getOwner(ca).name == "root" && !Files.isWritable(ca))
        val args = builder.command()
        val configIndex = args.indexOf("-c")
        check(configIndex >= 0 && configIndex + 1 < args.size)
        val path = Path.of(args[configIndex + 1])
        val config = JSONObject(Files.readString(path))
        check(config.getString("server") == "$GF_PEER:1086")
        val tls = config.getJSONObject("tls")
        check(tls.getString("sni") == "tls.fixture.test" && !tls.getBoolean("insecure"))
        check(!tls.has("ca") && !tls.has("pinSHA256"))
        tls.put("ca", ca.toString())
        Files.writeString(path, config.toString())
    }

    private fun installFixtureTrust(builder: ProcessBuilder, trojan: Boolean) {
        val ca = Path.of("/run/ozero-policy-lab/vmess-fixture/ca.pem")
        check(Files.getOwner(ca).name == "root" && !Files.isWritable(ca))
        val path = Path.of(builder.command().last())
        val config = JSONObject(Files.readString(path))
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        val endpoints = outbound.getJSONObject("settings").getJSONArray(if (trojan) "servers" else "vnext")
        check(endpoints.length() == 1 && endpoints.getJSONObject(0).getString("address") == GF_PEER)
        check(outbound.getString("protocol") == if (trojan) "trojan" else "vmess")
        val stream = outbound.getJSONObject("streamSettings")
        val tls = stream.getJSONObject("tlsSettings")
        check(stream.getString("network") == if (trojan) "tcp" else "ws")
        check(tls.getString("serverName") == "tls.fixture.test")
        if (!trojan) {
            check(stream.getJSONObject("wsSettings").getString("host") == "ws.fixture.test")
        }
        check(!tls.has("allowInsecure") && !tls.has("certificates"))
        check(!tls.has("pinnedPeerCertSha256") && !tls.has("verifyPeerCertByName"))
        tls.put("disableSystemRoot", true)
        tls.put(
            "certificates",
            JSONArray().put(JSONObject().put("usage", "verify").put("certificateFile", ca.toString())),
        )
        Files.writeString(path, config.toString())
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
                uuid = fixtureUuid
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
