package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.routing.RoutePlan

class SingboxPolicyTunRunnerTest {
    @Test
    fun `Linux policy routes assign the real resolver to the TUN without changing FakeIP or Windows DNS`() {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val hosts = listOf("203.0.113.1/32")
        targetWithCloseAction(mutableListOf(), "MASQUE", 24001) {}.use { active ->
            for (bypass in listOf(false, true)) {
                for (ipv6 in listOf(false, true)) {
                    val source = SingboxPolicyTunConfig.build(
                        policy, active, ipv6Enabled = ipv6, dnsServerAddress = "9.9.9.9",
                    )
                    val config = SingboxPolicyTunConfig.parse(source, active, bypassLan = bypass, ipv6Enabled = ipv6)
                    val plan = SingboxPolicyTunRunner.policyRoutePlan(
                        config,
                        hosts,
                        linux = true,
                        consentHandover = true,
                    )
                    assertEquals(listOf("9.9.9.9"), plan.dnsServers)
                    assertEquals(hosts, plan.bypassRoutes)
                    assertEquals(bypass, plan.bypassLan)
                    assertEquals("ozero-sbox", plan.interfaceName)
                    assertTrue(plan.externalTunnel && plan.consentHandover)
                    assertTrue((if (bypass) "8.0.0.0/7" else "0.0.0.0/1") in plan.tunnelRoutes)
                    assertTrue((if (bypass) "196.0.0.0/6" else "128.0.0.0/1") in plan.tunnelRoutes)
                    assertEquals(ipv6, plan.tunnelRoutes.any { ':' in it })
                    val windows = SingboxPolicyTunRunner.policyRoutePlan(config, hosts, false, false)
                    assertTrue(windows.dnsServers.isEmpty())
                    assertFalse(windows.externalTunnel)
                    assertThrows(IllegalArgumentException::class.java) {
                        SingboxPolicyTunRunner.policyRoutePlan(config, hosts + "9.9.9.9/32", true, false)
                    }
                }
            }
        }
    }

    @Test
    fun `explicit handover consent reaches the route configurator`() {
        val events = mutableListOf<String>()
        val consents = mutableListOf<Boolean>()
        val runner = SingboxPolicyTunRunner(
            process = FakeProcess(events),
            deviceFactory = PolicyTunDeviceLeaseFactory { AutoCloseable { events += "device.stop" } },
            routeFactory = PolicyTunRouteLeaseFactory { _, consentHandover ->
                consents += consentHandover
                AutoCloseable { events += "routes.stop" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { true },
        )

        assertEquals(
            SingboxPolicyTunRunner.State.Active,
            runner.start(validConfig(24000), target(events), consentHandover = true),
        )
        assertEquals(listOf(true), consents)
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
    }

    @Test
    fun `config is bound to the selected loopback proxy and fixed interface`() {
        val target = target()
        val config = SingboxPolicyTunConfig.parse(validConfig(24000), target)
        assertEquals("ozero-sbox", config.interfaceName)
        assertEquals(listOf("proxy.example"), config.upstreamHosts)
        assertFalse(config.toString().contains("127.0.0.1"))

        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(validConfig(24001), target)
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(
                validConfig(24000).replace("\"auto_route\": false", "\"auto_route\": true"),
                target,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(validConfig(24000).replace("ozero-sbox", "ozero-other"), target)
        }
        target.close()
    }

    @Test
    fun `policy config includes process detection dns hijack and sniff actions`() {
        val target = target()
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val json = SingboxPolicyTunConfig.build(policy, target, dnsServerAddress = "77.88.8.8")
        val root = org.json.JSONObject(json)
        assertTrue(root.getJSONObject("route").getBoolean("find_process"))
        assertEquals("sniff", root.getJSONObject("route").getJSONArray("rules").getJSONObject(0).getString("action"))
        val dnsRules = root.getJSONObject("route").getJSONArray("rules")
        val sniffedDnsRule = dnsRules.getJSONObject(1)
        assertEquals("hijack-dns", sniffedDnsRule.getString("action"))
        assertEquals("dns", sniffedDnsRule.getJSONArray("protocol").getString(0))
        val portFallbackRule = dnsRules.getJSONObject(2)
        assertEquals("hijack-dns", portFallbackRule.getString("action"))
        assertEquals(53, portFallbackRule.getJSONArray("port").getInt(0))
        assertEquals("fakeip", root.getJSONObject("dns").getJSONArray("servers").getJSONObject(0).getString("type"))
        assertEquals("77.88.8.8", SingboxPolicyTunConfig.parse(json, target).dnsServerAddress)
        target.close()
    }

    @Test
    fun `IPv6 addresses follow the preference and outbound capabilities`() {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val opera = target()
        val operaJson = SingboxPolicyTunConfig.build(policy, opera)
        val operaInbound = org.json.JSONObject(operaJson).getJSONArray("inbounds").getJSONObject(0)
        assertEquals(
            listOf("10.89.0.1/30"),
            (0 until operaInbound.getJSONArray("address").length())
                .map(operaInbound.getJSONArray("address")::getString),
        )
        assertFalse(SingboxPolicyTunConfig.parse(operaJson, opera).ipv6Enabled)

        val masque = targetWithCloseAction(mutableListOf(), "MASQUE", 24001) {}
        val masqueJson = SingboxPolicyTunConfig.build(policy, masque)
        val masqueInbound = org.json.JSONObject(masqueJson).getJSONArray("inbounds").getJSONObject(0)
        assertEquals(2, masqueInbound.getJSONArray("address").length())
        assertTrue(SingboxPolicyTunConfig.parse(masqueJson, masque).ipv6Enabled)

        val ipv4OnlyJson = SingboxPolicyTunConfig.build(policy, masque, ipv6Enabled = false)
        assertFalse(SingboxPolicyTunConfig.parse(ipv4OnlyJson, masque, ipv6Enabled = false).ipv6Enabled)
        assertEquals(
            1,
            org.json.JSONObject(ipv4OnlyJson).getJSONArray("inbounds").getJSONObject(0)
                .getJSONArray("address").length(),
        )
        opera.close()
        masque.close()
    }

    @Test
    fun `policy can map rules to every explicitly live engine target`() {
        val active = target()
        val second = PolicyTunTargetProxy.start(
            engine = object : DesktopProxyEngine, AutoCloseable {
                override val id: String = "MASQUE"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24001, closeAction = {})
                override fun close() = Unit
            },
            configJson = "{}",
            upstreamHosts = listOf("masque.example"),
        )
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.ENGINE,
            rules = listOf(
                DesktopRoutingRule(
                    id = "masque-rule",
                    priority = 10,
                    enabled = true,
                    domains = listOf("example.org"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "MASQUE",
                )
            ),
        )
        val json = SingboxPolicyTunConfig.build(policy, active, listOf(active, second))
        val config = SingboxPolicyTunConfig.parse(json, active, listOf(active, second))
        val root = org.json.JSONObject(json)
        val routeRules = root.getJSONObject("route").getJSONArray("rules")
        val masqueRule = (0 until routeRules.length())
            .map(routeRules::getJSONObject)
            .single { it.optJSONArray("domain")?.getString(0) == "example.org" }
        val masqueTag = masqueRule.getString("outbound")
        assertTrue(masqueTag.startsWith("ozero-engine-"))
        val outbounds = root.getJSONArray("outbounds")
        val masqueOutbound = (0 until outbounds.length())
            .map(outbounds::getJSONObject)
            .single { it.optString("tag") == masqueTag }
        assertEquals("127.0.0.1", masqueOutbound.getString("server"))
        assertEquals(24001, masqueOutbound.getInt("server_port"))
        assertEquals(listOf("masque.example", "proxy.example"), config.upstreamHosts.sorted())
        active.close()
        second.close()
    }

    @Test
    fun `unused Telegram WSS target does not create Windows WARP underlay routes`() {
        val previousOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", "Windows 11")
            val warp = DesktopPolicyTunBridgeTarget(
                engineId = "warp",
                interfaceName = "ozeroW12345678",
                upstreamHosts = listOf("162.159.192.1"),
            )
            val tgwss = DesktopPolicyTunProxyTarget(
                ru.ozero.desktop.vpn.routing.DesktopRoutingProxyTarget.fromRunningSession(
                    ProxyEngineSession("127.0.0.1", 24010, closeAction = {}),
                    "tgwss",
                    listOf("149.154.175.50"),
                ),
            )

            val json = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                warp,
                listOf(warp, tgwss),
            )
            val parsed = SingboxPolicyTunConfig.parse(json, warp, listOf(warp, tgwss))

            assertTrue(parsed.warpTelegramRoutes.isEmpty())

            val telegramPolicy = DesktopRoutingPolicy(
                defaultAction = DesktopRoutingAction.BLOCK,
                rules = listOf(
                    DesktopRoutingRule(
                        id = "telegram-wss",
                        priority = 10,
                        enabled = true,
                        domains = listOf("telegram.org"),
                        action = DesktopRoutingAction.ENGINE,
                        engineId = "tgwss",
                    )
                ),
            )
            val routedJson = SingboxPolicyTunConfig.build(telegramPolicy, warp, listOf(warp, tgwss))
            val routedConfig = SingboxPolicyTunConfig.parse(routedJson, warp, listOf(warp, tgwss))

            assertTrue(routedConfig.warpTelegramRoutes.isNotEmpty())
            assertEquals(RoutePlan.SINGBOX_LINUX_INTERFACE, routedConfig.interfaceName)
            assertTrue(routedConfig.warpTelegramRoutes.all { it.interfaceName == warp.interfaceName })
            assertTrue(routedConfig.warpTelegramRoutes.all { it.interfaceName != routedConfig.interfaceName })
            assertEquals(
                routedConfig.warpTelegramRoutes,
                RoutePlan(
                    interfaceName = routedConfig.interfaceName,
                    addresses = routedConfig.addresses,
                    fwmark = null,
                    tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
                    bypassRoutes = listOf("162.159.192.1/32"),
                    warpTelegramRoutes = routedConfig.warpTelegramRoutes,
                ).warpTelegramRoutes,
            )
        } finally {
            if (previousOsName ==
                null
            ) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", previousOsName)
            }
        }
    }

    @Test
    fun `bridge outbound is interface pinned and resolves fake ip domains first`() {
        val target = DesktopPolicyTunBridgeTarget(
            engineId = "FPTN",
            interfaceName = "ozero-fptn",
            upstreamHosts = listOf("203.0.113.4"),
            parentHelperLeaseId = "12345678-1234-4234-8234-123456789abc",
        )
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val json = SingboxPolicyTunConfig.build(policy, target)
        assertTrue(json.contains("\"type\":\"bridge\""))
        assertTrue(json.contains("\"interface\":\"ozero-fptn\""))
        assertTrue(json.contains("\"action\":\"resolve\""))
        val resolver = org.json.JSONObject(json).getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
        // Bridge cannot carry DNS sockets, so the resolver is pinned to the tunnel interface.
        assertEquals("ozero-fptn", resolver.getString("bind_interface"))
        assertFalse(resolver.has("detour"))
        assertFalse(json.contains("\"detour\":\"direct\""))
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(
                json.replace("\"bind_interface\":\"ozero-fptn\"", "\"bind_interface\":\"eth0\""),
                target,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(
                json.replace("\"bind_interface\":\"ozero-fptn\"", "\"detour\":\"direct\""),
                target,
            )
        }
        val parsed = SingboxPolicyTunConfig.parse(json, target)
        assertEquals("12345678-1234-4234-8234-123456789abc", parsed.parentHelperLeaseId)
        assertEquals(listOf(SingboxPolicyTunConfig.BRIDGE_TABLE_INDEX_BASE), parsed.bridgeRouteTables)
        assertFalse(parsed.upstreamHosts.contains(SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS))
    }

    @Test
    fun `bridge domain policy is routed during prematch before protocol sniffing`() {
        val target = DesktopPolicyTunBridgeTarget(
            engineId = "FPTN",
            interfaceName = "ozero-fptn",
            upstreamHosts = listOf("203.0.113.4"),
            parentHelperLeaseId = "12345678-1234-4234-8234-123456789abc",
        )
        val policy = DesktopRoutingPolicy(
            defaultAction = DesktopRoutingAction.BLOCK,
            rules = listOf(
                DesktopRoutingRule(
                    id = "domain-through-bridge",
                    priority = 10,
                    enabled = true,
                    domains = listOf("example.org"),
                    action = DesktopRoutingAction.ENGINE,
                    engineId = "FPTN",
                )
            ),
        )

        val config = org.json.JSONObject(SingboxPolicyTunConfig.build(policy, target))
        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        val rules = config.getJSONObject("route").getJSONArray("rules")
        val domainRule = (0 until rules.length())
            .map(rules::getJSONObject)
            .single { it.optJSONArray("domain")?.getString(0) == "example.org" }

        // sing-box 1.13+ rejects legacy inbound sniff fields; bridge mode also has no sniff action.
        assertFalse(inbound.has("sniff"))
        assertFalse(inbound.has("sniff_override_destination"))
        assertTrue((0 until rules.length()).none { rules.getJSONObject(it).optString("action") == "sniff" })
        val sniffedDnsRule = rules.getJSONObject(0)
        assertEquals("hijack-dns", sniffedDnsRule.getString("action"))
        assertEquals("dns", sniffedDnsRule.getJSONArray("protocol").getString(0))
        val portFallbackRule = rules.getJSONObject(1)
        assertEquals("hijack-dns", portFallbackRule.getString("action"))
        assertEquals(53, portFallbackRule.getJSONArray("port").getInt(0))
        assertEquals("resolve", rules.getJSONObject(2).getString("action"))
        assertEquals(domainRule.getString("outbound"), domainRule.getJSONArray("preferred_by").getString(0))
        assertTrue((0 until rules.length()).none { rules.getJSONObject(it).optString("action") == "sniff" })
    }

    @Test
    fun `runner owns startup and cleanup in fail-closed order`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val target = target(events)

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(validConfig(24000), target))
        assertEquals(listOf("device.start", "process.start", "routes.start"), events)

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "device.start",
                "process.start",
                "routes.start",
                "process.stop",
                "routes.stop",
                "device.stop",
                "target.stop",
                "engine.close",
            ),
            events,
        )
    }

    @Test
    fun `runner installs Bridge policy routes before starting sing-box`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val outbound = DesktopPolicyTunBridgeTarget(
            engineId = "FPTN",
            interfaceName = "ozero-fptn",
            upstreamHosts = listOf("203.0.113.4"),
        )
        val target = PolicyTunTargetBridge(
            outboundTarget = outbound,
            targetOwner = AutoCloseable { events += "target.stop" },
            exited = { false },
            exit = null,
        )
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            outbound,
        )
        assertEquals(
            listOf(SingboxPolicyTunConfig.BRIDGE_TABLE_INDEX_BASE),
            SingboxPolicyTunConfig.parse(config, outbound).bridgeRouteTables,
        )

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config, listOf(target)))
        assertEquals(listOf("device.start", "routes.start", "process.start"), events)

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertEquals(
            listOf(
                "device.start",
                "routes.start",
                "process.start",
                "process.stop",
                "routes.stop",
                "device.stop",
                "target.stop",
            ),
            events,
        )
    }

    @Test
    fun `failed helper start releases installed bridge routes and permits reconnect`() {
        val events = mutableListOf<String>()
        var attempts = 0
        val originalFailure = IllegalStateException("start failed")
        val process = LinuxHelperPolicyTunProcess(
            stopLease = { _, _ -> events += "helper.stop" },
            startLease = { leaseId, _ ->
                attempts++
                events += "helper.start"
                if (attempts == 1) throw originalFailure
                ru.ozero.desktop.vpn.linux.LinuxHelperSessionLease(
                    leaseId,
                    ru.ozero.desktop.vpn.linux.LinuxHelperReady("READY", pid = 1),
                    CompletableFuture(),
                ) { events += "helper.stop" }
            },
        )
        val runner = runner(process, events)
        val outbound = DesktopPolicyTunBridgeTarget("FPTN", "ozero-fptn", listOf("203.0.113.4"))
        fun bridge() = PolicyTunTargetBridge(outbound, AutoCloseable { events += "target.stop" }, { false }, null)
        val config = SingboxPolicyTunConfig.build(
            DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
            outbound,
        )

        val failed = runner.start(config, listOf(bridge())) as SingboxPolicyTunRunner.State.Failed
        assertEquals(originalFailure, failed.failure?.cause)
        assertEquals(
            listOf(
                "device.start", "routes.start", "helper.start", "helper.stop",
                "routes.stop", "device.stop", "target.stop",
            ),
            events,
        )
        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(config, listOf(bridge())))
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
    }

    @Test
    fun `process startup failures preserve their detail and clean up before returning`() {
        val cases = listOf(
            PolicyTunProcess.State.Failed("process creation failed") to "process creation failed",
            PolicyTunProcess.State.Stopped to "sing-box did not start.",
        )

        cases.forEach { (startState, expectedMessage) ->
            val events = mutableListOf<String>()
            val process = FakeProcess(events, startState)
            val runner = runner(process, events)

            val failed = runner.start(validConfig(24000), target(events)) as SingboxPolicyTunRunner.State.Failed
            assertEquals(expectedMessage, failed.message)
            assertTrue(failed.failure != null)
            assertEquals(
                listOf("device.start", "process.start", "process.stop", "device.stop", "target.stop", "engine.close"),
                events,
            )
        }
    }

    @Test
    fun `unexpected process exit keeps route and device leases until explicit stop`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val target = target(events)
        runner.start(validConfig(24000), target)

        process.exit.complete(9)
        assertTrue(runner.state() is SingboxPolicyTunRunner.State.Failed)
        assertFalse(events.contains("routes.stop"))
        assertFalse(events.contains("device.stop"))
        assertFalse(events.contains("target.stop"))

        runner.stop()
        assertTrue(events.indexOf("routes.stop") > events.indexOf("process.stop"))
        assertTrue(events.indexOf("device.stop") > events.indexOf("routes.stop"))
        assertTrue(events.indexOf("target.stop") > events.indexOf("device.stop"))
    }

    @Test
    fun `failed readiness stops process and releases device before target`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable {
                    events +=
                        "device.stop"
                }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ -> error("route lease must not start") },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { false },
            startupTimeoutMillis = 1,
            pollIntervalMillis = 1,
        )
        val target = target(events)
        val state = runner.start(validConfig(24000), target)

        assertTrue(state is SingboxPolicyTunRunner.State.Failed)
        assertEquals(
            listOf("device.start", "process.start", "process.stop", "device.stop", "target.stop", "engine.close"),
            events,
        )
    }

    @Test
    fun `bridge start accepts a helper-owned TUN that is up before sing-box attaches its carrier`() {
        val events = mutableListOf<String>()
        val probed = mutableListOf<String>()
        val runner = SingboxPolicyTunRunner(
            process = FakeProcess(events),
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable { events += "device.stop" }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.start"
                AutoCloseable { events += "routes.stop" }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = object : PolicyTunInterfaceProbe {
                override fun isReady(interfaceName: String): Boolean {
                    probed += "ready"
                    return events.contains("process.start")
                }

                override fun isConfigured(interfaceName: String): Boolean {
                    probed += "configured"
                    return true
                }
            },
            startupTimeoutMillis = 1_000,
            pollIntervalMillis = 1,
        )
        val bridge = PolicyTunTargetBridge(
            DesktopPolicyTunBridgeTarget(
                engineId = "WARP",
                interfaceName = "ozero-warp0",
                upstreamHosts = listOf("162.159.192.1"),
                parentHelperLeaseId = "12345678-1234-4234-8234-123456789abc",
            ),
            targetOwner = AutoCloseable { events += "target.stop" },
            exited = { false },
            exit = null,
        )

        val state = runner.start(DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()), listOf(bridge))

        assertTrue(state is SingboxPolicyTunRunner.State.Active, state.toString())
        assertEquals("configured", probed.first())
        assertEquals(listOf("device.start", "routes.start", "process.start"), events)
        runner.stop()
    }

    @Test
    fun `linux sysfs state reports administrative up without requiring carrier`() {
        val root = java.nio.file.Files.createTempDirectory("ozero-sysfs-")
        try {
            fun flags(name: String, value: String) {
                java.nio.file.Files.createDirectories(root.resolve(name))
                java.nio.file.Files.writeString(root.resolve(name).resolve("flags"), value)
            }
            flags("ozero-sbox", "0x1091\n")
            flags("ozero-down", "0x1090\n")
            flags("ozero-bad", "not-hex\n")
            val state = LinuxSysfsInterfaceState(root)

            assertTrue(state.isAdministrativelyUp("ozero-sbox"))
            assertFalse(state.isAdministrativelyUp("ozero-down"))
            assertFalse(state.isAdministrativelyUp("ozero-bad"))
            assertFalse(state.isAdministrativelyUp("ozero-missing"))
            assertFalse(state.isAdministrativelyUp("../ozero-sbox"))
            assertFalse(state.isAdministrativelyUp("x".repeat(16)))
        } finally {
            java.nio.file.Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(java.nio.file.Files::delete)
            }
        }
    }

    @Test
    fun `route cleanup failure retains device and target for retry`() {
        val events = mutableListOf<String>()
        val process = FakeProcess(events)
        var failClose = true
        val runner = SingboxPolicyTunRunner(
            process = process,
            deviceFactory = PolicyTunDeviceLeaseFactory {
                events += "device.start"
                AutoCloseable {
                    events +=
                        "device.stop"
                }
            },
            routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
                events += "routes.start"
                AutoCloseable {
                    events += "routes.stop"
                    if (failClose) error("cleanup failed")
                }
            },
            privateDataDirectory = Path.of("/private"),
            interfaceProbe = PolicyTunInterfaceProbe { true },
        )
        val target = target(events)
        runner.start(validConfig(24000), target)

        assertTrue(runner.stop() is SingboxPolicyTunRunner.State.Failed)
        assertFalse(events.contains("device.stop"))
        assertFalse(events.contains("target.stop"))
        failClose = false
        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
        assertTrue(events.indexOf("routes.stop") < events.indexOf("device.stop"))
    }

    @Test
    fun `target cleanup retry does not close targets already released`() {
        val events = mutableListOf<String>()
        var failFirstTargetClose = true
        val first = targetWithCloseAction(events, "OPERA", 24000) {
            if (failFirstTargetClose) {
                failFirstTargetClose = false
                error("first target close failed")
            }
        }
        val second = targetWithCloseAction(events, "MASQUE", 24001) {}
        val process = FakeProcess(events)
        val runner = runner(process, events)
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())

        assertEquals(SingboxPolicyTunRunner.State.Active, runner.start(policy, listOf(first, second)))
        assertTrue(runner.stop() is SingboxPolicyTunRunner.State.Failed)
        assertEquals(1, events.count { it == "MASQUE.session.close" })
        assertEquals(1, events.count { it == "MASQUE.engine.close" })
        assertEquals(1, events.count { it == "OPERA.session.close" })
        assertEquals(1, events.count { it == "OPERA.engine.close" })

        assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())

        assertEquals(1, events.count { it == "MASQUE.session.close" })
        assertEquals(1, events.count { it == "MASQUE.engine.close" })
        assertEquals(2, events.count { it == "OPERA.session.close" })
        assertEquals(2, events.count { it == "OPERA.engine.close" })
        assertTrue(events.indexOf("MASQUE.engine.close") < events.indexOf("OPERA.session.close"))
        assertTrue(events.lastIndexOf("OPERA.engine.close") > events.lastIndexOf("OPERA.session.close"))
    }

    private fun runner(process: PolicyTunProcess, events: MutableList<String>) = SingboxPolicyTunRunner(
        process = process,
        deviceFactory = PolicyTunDeviceLeaseFactory {
            events += "device.start"
            AutoCloseable { events += "device.stop" }
        },
        routeFactory = PolicyTunRouteLeaseFactory { _, _ ->
            events += "routes.start"
            AutoCloseable { events += "routes.stop" }
        },
        privateDataDirectory = Path.of("/private"),
        interfaceProbe = PolicyTunInterfaceProbe { true },
    )

    private fun target(events: MutableList<String> = mutableListOf()): PolicyTunTargetProxy =
        PolicyTunTargetProxy.start(
            engine = object : DesktopProxyEngine, AutoCloseable {
                override val id: String = "OPERA"
                override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", 24000) {
                    events += "target.stop"
                }
                override fun close() {
                    events += "engine.close"
                }
            },
            configJson = "{}",
            upstreamHosts = listOf("proxy.example"),
        )

    private fun targetWithCloseAction(
        events: MutableList<String>,
        engineId: String,
        port: Int,
        closeAction: () -> Unit,
    ): PolicyTunTargetProxy = PolicyTunTargetProxy.start(
        engine = object : DesktopProxyEngine, AutoCloseable {
            override val id: String = engineId
            override fun start(configJson: String) = ProxyEngineSession("127.0.0.1", port, closeAction = {
                events += "$engineId.session.close"
                closeAction()
            })
            override fun close() {
                events += "$engineId.engine.close"
            }
        },
        configJson = "{}",
        upstreamHosts = listOf("$engineId.example"),
    )

    private fun validConfig(port: Int) =
        """
        {
          "log": {"level": "warn"},
          "inbounds": [{"type": "tun", "interface_name": "ozero-sbox", "address": ["10.89.0.1/30"], "mtu": 1280, "auto_route": false, "strict_route": true}],
          "outbounds": [
            {"type": "socks", "tag": "engine", "server": "127.0.0.1", "server_port": $port},
            {"type": "direct", "tag": "direct"},
            {"type": "block", "tag": "block"}
          ],
          "dns": {
            "servers": [
              {"type": "fakeip", "tag": "ozero-fakeip"},
              {"type": "udp", "tag": "ozero-engine-dns", "server": "1.1.1.1", "server_port": 53, "detour": "engine"}
            ],
            "rules": [{"action": "route", "server": "ozero-fakeip"}],
            "final": "ozero-engine-dns"
          },
          "route": {"find_process": true, "auto_detect_interface": true, "final": "engine", "rules": []}
        }
        """.trimIndent()

    private class FakeProcess(
        private val events: MutableList<String>,
        private val startState: PolicyTunProcess.State = PolicyTunProcess.State.Running(12),
    ) : PolicyTunProcess {
        val exit = CompletableFuture<Int>()
        private var current: PolicyTunProcess.State = PolicyTunProcess.State.Stopped

        override fun start(configJson: String, privateDataDirectory: Path): PolicyTunProcess.State {
            events += "process.start"
            current = startState
            return current
        }

        override fun state(): PolicyTunProcess.State =
            if (exit.isDone) PolicyTunProcess.State.Failed("exited") else current

        override fun exitSignal() = exit.minimalCompletionStage()

        override fun stop(): PolicyTunProcess.State {
            events += "process.stop"
            current = PolicyTunProcess.State.Stopped
            exit.cancel(false)
            return current
        }
    }
}
