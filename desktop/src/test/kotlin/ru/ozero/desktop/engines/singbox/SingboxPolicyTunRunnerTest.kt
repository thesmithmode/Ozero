package ru.ozero.desktop.engines.singbox

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.DesktopProxyEngine
import ru.ozero.desktop.vpn.core.ProxyEngineSession
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.routing.RoutePlan

internal class SingboxPolicyTunRunnerTest : SingboxPolicyTunRunnerTestFixture() {
    @Test
    fun `effective IPv6 is reported only for a successfully started policy tunnel`() {
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        for ((engine, requested, effective) in listOf(
            Triple("OPERA", true, false),
            Triple("MASQUE", true, true),
            Triple("MASQUE", false, false),
        )) {
            val events = mutableListOf<String>()
            val runner = runner(FakeProcess(events), events)
            val target = targetWithCloseAction(events, engine, 24001) {}
            val source = SingboxPolicyTunConfig.build(policy, target, ipv6Enabled = requested)
            assertNull(runner.effectiveIpv6Enabled)
            assertEquals(
                SingboxPolicyTunRunner.State.Active,
                runner.start(source, listOf(target), ipv6Enabled = requested),
            )
            assertEquals(effective, runner.effectiveIpv6Enabled)
            assertEquals(SingboxPolicyTunRunner.State.Stopped, runner.stop())
            assertNull(runner.effectiveIpv6Enabled)
        }
    }

    @Test
    fun `failed startup does not report an effective IPv6 state`() {
        val events = mutableListOf<String>()
        val runner = runner(FakeProcess(events, PolicyTunProcess.State.Failed("startup failed")), events)
        val target = targetWithCloseAction(events, "MASQUE", 24001) {}
        val policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList())
        val source = SingboxPolicyTunConfig.build(policy, target)
        assertTrue(runner.start(source, listOf(target)) is SingboxPolicyTunRunner.State.Failed)
        assertNull(runner.effectiveIpv6Enabled)
        runner.stop()
    }

    @Test
    fun `policy routes assign the real resolver to the protected TUN without changing FakeIP`() {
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
                    assertEquals(listOf("9.9.9.9"), windows.dnsServers)
                    assertTrue(windows.externalTunnel)
                    assertThrows(IllegalArgumentException::class.java) {
                        SingboxPolicyTunRunner.policyRoutePlan(config, hosts + "9.9.9.9/32", false, false)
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
            assertTrue(
                routedConfig.warpTelegramRoutes.any { it.destinationPrefix == "1.1.1.1/32" },
                "Pinned WARP DoH route must be added only to the TGWSS scoped policy",
            )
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
}
