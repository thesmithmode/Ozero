package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.parallel.ResourceLock
import org.junit.jupiter.api.parallel.Resources
import ru.ozero.desktop.vpn.routing.DesktopRoutingAction
import ru.ozero.desktop.vpn.routing.DesktopRoutingPolicy
import ru.ozero.desktop.vpn.routing.LinuxRouteHandoverIdentity
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.desktop.vpn.core.SocksCredentials
import ru.ozero.shared.routingui.RoutingConfig
import ru.ozero.shared.routingui.RoutingDnsMode
import ru.ozero.shared.routingui.RoutingGroup
import ru.ozero.shared.routingui.RoutingGroupAction
import ru.ozero.shared.routingui.RoutingGroupSources
import ru.ozero.shared.routingui.RoutingPresets

class SingboxPolicyTunConfigAdmissionTest {
    @Test
    fun `explicit tunnel DNS retains domain metadata and stays on the active target`() {
        val policy = RoutingConfig(
            groups = listOf(
                RoutingGroup(
                    "domain", "Domain", true, RoutingGroupAction.Auto,
                    RoutingGroupSources(domains = listOf("example.org")),
                    dnsMode = RoutingDnsMode.TUNNEL,
                ),
            ),
            privateDirect = false,
        )
        val bridge = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
        for (target in listOf(socks("opera"), bridge)) {
            val source = SingboxPolicyTunConfig.build(policy, target)
            val dns = JSONObject(source).getJSONObject("dns")
            val protectedTag = if (target.isBridge) {
                SingboxPolicyTunConfig.RESOLVE_DNS_TAG
            } else {
                SingboxPolicyTunConfig.ENGINE_DNS_TAG
            }
            assertTrue(dns.getBoolean("reverse_mapping"))
            assertEquals(protectedTag, dns.getString("final"))
            val rules = dns.getJSONArray("rules")
            val domainRule = (0 until rules.length()).map { rules.getJSONObject(it) }.single { it.has("domain") }
            assertEquals(protectedTag, domainRule.getString("server"))
            val servers = dns.getJSONArray("servers")
            val resolver = (0 until servers.length()).map { servers.getJSONObject(it) }
                .single { it.getString("tag") == protectedTag }
            if (target.isBridge) {
                assertEquals(target.interfaceName, resolver.getString("bind_interface"))
                assertTrue(!resolver.has("detour"))
            } else {
                assertEquals("engine", resolver.getString("detour"))
                assertTrue(!resolver.has("bind_interface"))
            }
            SingboxPolicyTunConfig.parse(source, target)
            val withoutMapping = mutate(JSONObject(source)) { getJSONObject("dns").remove("reverse_mapping") }
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(withoutMapping, target) }
        }
    }

    @Test
    fun `SOCKS policy DNS cannot be rebound to a physical interface or lose its engine detour`() {
        val target = socks("singbox")
        val source = JSONObject(build(target))
        val dnsTag = SingboxPolicyTunConfig.ENGINE_DNS_TAG

        fun changeResolver(change: JSONObject.() -> Unit): String = mutate(source) {
            val servers = getJSONObject("dns").getJSONArray("servers")
            val resolver = (0 until servers.length())
                .map { servers.getJSONObject(it) }
                .single { it.getString("tag") == dnsTag }
            resolver.change()
        }

        val valid = SingboxPolicyTunConfig.parse(source.toString(), target)
        assertEquals(SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS, valid.dnsServerAddress)
        val unsafe = listOf(
            changeResolver { put("bind_interface", "eth0") },
            changeResolver { remove("detour") },
            changeResolver { put("detour", "direct") },
            changeResolver { put("type", "local") },
            changeResolver { put("server", "127.0.0.1:53") },
            changeResolver { put("server_port", 53.5) },
            mutate(source) { getJSONObject("dns").put("final", "ozero-fakeip") },
            mutate(source) { getJSONObject("dns").getJSONArray("servers").put(JSONObject().put("tag", dnsTag)) },
        )
        unsafe.forEach { config ->
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(config, target) }
        }
    }

    @Test
    fun `v3 builder validates both resolvers and every live target including unused ones`() {
        val config = RoutingPresets.russia()
        val active = socks("masque")
        for (invalid in listOf("1.2.3.256", "9..9.9", "1.1.s.1", "2001:db8::1", "1.1.1.01")) {
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(config, active, dnsServerAddress = invalid)
            }
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(config, active, directDnsAddress = invalid)
            }
        }
        val invalidTargets = listOf(
            socks("opera", upstreamHosts = emptyList()),
            socks("opera", outboundType = "direct"),
            socks("opera", outboundType = "bridge"),
        )
        invalidTargets.forEach { extra ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(config, active, listOf(active, extra))
            }
        }
    }

    @Test
    fun `signed and non ASCII DNS octets are not canonical IPv4 addresses`() {
        val target = socks("masque")
        for (invalid in listOf("+1.1.1.1", "-0.1.1.1", "１.1.1.1")) {
            assertThrows(IllegalArgumentException::class.java) { build(target, dnsServerAddress = invalid) }
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(RoutingPresets.russia(), target, directDnsAddress = invalid)
            }
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `active bridge substitution cannot bypass the Linux single bridge limit`() {
        val primary = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
        val secondary = DesktopPolicyTunBridgeTarget("fptn", "ozeroFptn1", listOf("192.0.2.2"))
        val registered = listOf(socks(primary.engineId), secondary)
        val os = System.setProperty("os.name", "Linux")
        try {
            val failure = assertThrows(IllegalArgumentException::class.java) { build(primary, registered) }
            assertEquals("Linux supports one helper-owned bridge egress target at a time.", failure.message)
        } finally {
            System.setProperty("os.name", os)
        }
    }

    @Test
    fun `bridge admission bounds interface names engine identifiers and bypass lists`() {
        val hosts = List(128) { "proxy-$it.example" }
        val bridge = DesktopPolicyTunBridgeTarget("a".repeat(128), "ozero1234567890", hosts)
        assertEquals(128, bridge.upstreamHosts.size)
        assertEquals("ozero1234567890", bridge.outboundJson().getString("interface"))
        assertNull(bridge.host)
        assertNull(bridge.port)
        assertThrows(IllegalArgumentException::class.java) { bridge.copy(upstreamHosts = emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { bridge.copy(upstreamHosts = hosts + "extra.example") }
        for (id in listOf("-engine", "a".repeat(129), "bad tag")) {
            assertThrows(IllegalArgumentException::class.java) { bridge.copy(engineId = id) }
        }
        for (name in listOf("eth0", "ozero12345678901", "ozero/alias")) {
            assertThrows(IllegalArgumentException::class.java) { bridge.copy(interfaceName = name) }
        }
    }

    @Test
    fun `parser rejects mistyped logging and missing reserved tags even with unrelated extra outbounds`() {
        val target = socks("opera")
        val source = JSONObject(build(target))
        val invalid = listOf(
            mutate(source) { getJSONObject("log").put("level", 2) },
            mutate(source) { getJSONArray("outbounds").getJSONObject(1).put("tag", "alternate") },
            mutate(source) { getJSONArray("outbounds").getJSONObject(2).put("tag", "alternate") },
        )
        invalid.forEach { json ->
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(json, target) }
        }
        val unknownPort = object : DesktopPolicyTunOutboundTarget by target {
            override val port: Int? = null
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(source.toString(), unknownPort)
        }
    }

    @Test
    fun `route plan rejects loopback bypass addresses in both families`() {
        val target = socks("masque")
        val config = SingboxPolicyTunConfig.parse(build(target), target)
        for (route in listOf("127.0.0.2/32", "::1/128")) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunRunner.policyRoutePlan(config, listOf(route), linux = true, consentHandover = false)
            }
            assertTrue(failure.message.orEmpty().contains("loopback"))
        }
    }

    @Test
    fun `route plan rejects FakeIP conflicts and DNS collisions on both platforms`() {
        val target = socks("masque")
        val config = SingboxPolicyTunConfig.parse(build(target), target)
        val conflicts = listOf("198.18.0.1/32", "198.19.255.254/32", "fc00:3fff::1/128")
        for (linux in listOf(false, true)) {
            for (route in conflicts) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunRunner.policyRoutePlan(config, listOf(route), linux, consentHandover = false)
                }
                assertEquals("An upstream bypass route conflicts with the policy TUN FakeIP range.", failure.message)
            }
            val routes = listOf("198.20.0.1/32", "fc00:4000::1/128")
            val identity = LinuxRouteHandoverIdentity("tun0", 7, "systemd-wg-quick").takeIf { linux }
            val plan = SingboxPolicyTunRunner.policyRoutePlan(
                config, routes, linux, consentHandover = true, handoverIdentity = identity,
            )
            assertEquals(routes, plan.bypassRoutes)
            assertTrue(plan.externalTunnel)
            assertTrue(plan.consentHandover)
            assertEquals(identity, plan.handoverIdentity)
        }
        val dnsRoute = listOf("${config.dnsServerAddress}/32")
        for (linux in listOf(false, true)) {
            val dnsCollision = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunRunner.policyRoutePlan(config, dnsRoute, linux, consentHandover = false)
            }
            assertEquals("The policy DNS server conflicts with an upstream bypass route.", dnsCollision.message)
        }
    }

    @Test
    fun `builder rejects incomplete or ambiguous live target sets`() {
        val active = socks("opera")
        val other = socks("masque")

        assertThrows(IllegalArgumentException::class.java) {
            build(active, listOf(other))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(active, listOf(active, socks("opera")))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(active, listOf(active) + (1..16).map { socks("engine-$it") })
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(socks("empty", upstreamHosts = emptyList()))
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(active, dnsServerAddress = "01.1.1.1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            build(socks("incompatible", outboundType = "direct"))
        }
    }

    @Test
    fun `parser rejects outbound references outside the validated tag set`() {
        val target = socks("opera")
        val source = JSONObject(build(target))

        val unknownDetour = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").getJSONObject(1).put("detour", "missing")
        }
        val nonStringDetour = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").getJSONObject(1).put("detour", 7)
        }
        val unknownSelector = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").put(
                JSONObject().put("type", "selector").put("tag", "extra-selector")
                    .put("outbounds", JSONArray().put("missing")),
            )
        }
        val nonStringSelector = JSONObject(source.toString()).apply {
            getJSONArray("outbounds").put(
                JSONObject().put("type", "selector").put("tag", "extra-selector")
                    .put("outbounds", JSONArray().put(7)),
            )
        }
        val unknownRoute = JSONObject(source.toString()).apply {
            getJSONObject("route").getJSONArray("rules").getJSONObject(0).put("outbound", "missing")
        }

        listOf(unknownDetour, nonStringDetour, unknownSelector, nonStringSelector, unknownRoute).forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(invalid.toString(), target)
            }
        }
    }

    @Test
    fun `parser enforces source size bound before JSON interpretation`() {
        val oversized = " ".repeat(SingboxPolicyTunConfig.MAX_CONFIG_BYTES + 1)

        val failure = assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyTunConfig.parse(oversized, socks("opera"))
        }

        assertTrue(failure.message.orEmpty().contains("size limit"))
    }

    @Test
    fun `parser rejects malformed structural section and outbound matrices`() {
        val target = socks("opera")
        val valid = JSONObject(build(target))
        val inbound = valid.getJSONArray("inbounds").getJSONObject(0)
        val outbounds = valid.getJSONArray("outbounds")
        val route = valid.getJSONObject("route")
        val dns = valid.getJSONObject("dns")
        val realDns = dns.getJSONArray("servers").getJSONObject(1)
        val invalidConfigs = listOf(
            "",
            "not-json",
            mutate(valid) { remove("log") },
            mutate(valid) { put("log", JSONObject().put("level", "debug")) },
            mutate(valid) { put("log", JSONObject().put("level", "warn").put("output", "file")) },
            mutate(valid) { remove("inbounds") },
            mutate(valid) { put("inbounds", JSONArray()) },
            mutate(valid) { put("inbounds", JSONArray().put("tun")) },
            mutate(valid) {
                put("inbounds", JSONArray().put(getJSONArray("inbounds").get(0)).put(getJSONArray("inbounds").get(0)))
            },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("type", "mixed") },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("interface_name", "eth0") },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).remove("address") },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("address", JSONArray().put("bad")) },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("mtu", "1500") },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("mtu", 1500) },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).remove("auto_route") },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("auto_route", true) },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).remove("strict_route") },
            mutate(valid) { getJSONArray("inbounds").getJSONObject(0).put("strict_route", false) },
            mutate(valid) { remove("outbounds") },
            mutate(valid) { put("outbounds", JSONArray().put(JSONObject())) },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(0).put("type", "") },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(0).put("tag", " engine") },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(0).put("tag", "direct") },
            mutate(valid) { getJSONArray("outbounds").put(getJSONArray("outbounds").getJSONObject(0)) },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(0).put("server", "192.0.2.1") },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(0).put("server_port", "24000") },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(0).put("server_port", 24001) },
            mutate(valid) { getJSONArray("outbounds").remove(1) },
            mutate(valid) { getJSONArray("outbounds").getJSONObject(1).put("type", "block") },
            mutate(valid) { remove("route") },
            mutate(valid) { getJSONObject("route").put("auto_detect_interface", false) },
            mutate(valid) { getJSONObject("route").put("find_process", false) },
            mutate(valid) { getJSONObject("route").put("final", "missing") },
            mutate(valid) { getJSONObject("route").getJSONArray("rules").put("bad-rule") },
            mutate(valid) {
                getJSONObject("route").getJSONArray("rules").getJSONObject(0).put("outbound", 7)
            },
        ) + malformedDnsSections(valid)

        assertEquals(1, inbound.getJSONArray("address").length())
        assertTrue(outbounds.length() >= 3)
        assertEquals("engine", route.getString("final"))
        assertEquals("engine", realDns.getString("detour"))
        invalidConfigs.forEachIndexed { index, config ->
            assertThrows(IllegalArgumentException::class.java, {
                SingboxPolicyTunConfig.parse(config, target)
            }, "invalid config matrix index=$index")
        }
    }

    private fun malformedDnsSections(valid: JSONObject): List<String> = listOf(
        mutate(valid) { remove("dns") },
        mutate(valid) { getJSONObject("dns").remove("servers") },
        mutate(valid) { getJSONObject("dns").put("servers", "bad") },
        mutate(valid) { getJSONObject("dns").put("servers", JSONArray()) },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").put("bad-server") },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").remove(0) },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").getJSONObject(0).put("tag", "unknown") },
        mutate(valid) {
            val servers = getJSONObject("dns").getJSONArray("servers")
            servers.put(JSONObject(servers.getJSONObject(0).toString()))
        },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").put(JSONObject().put("tag", "unknown")) },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("type", "tcp") },
        mutate(valid) {
            getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server", "not-ip")
        },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server", "256.1.1.1") },
        mutate(valid) { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server", "01.1.1.1") },
        mutate(valid) {
            getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server_port", 54)
        },
        mutate(valid) { getJSONObject("dns").put("final", "ozero-fakeip") },
        mutate(valid) {
            getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                .put("detour", "direct")
        },
    )

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `builder parser and DNS preserve default action and IPv6 capability matrix`() {
        val target = socks("singbox", supportsIpv6 = true)
        val cases = listOf(
            DesktopRoutingAction.ENGINE to "engine",
            DesktopRoutingAction.DIRECT to "direct",
            DesktopRoutingAction.BLOCK to "block",
        )
        val previous = System.getProperty("os.name")
        try {
            for ((action, expectedFinal) in cases) {
                for (ipv6 in listOf(false, true)) {
                    assertPolicyCase(target, action, expectedFinal, ipv6)
                }
            }
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows rejects direct rules only when enabled and retains active block rules`() {
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val direct = DesktopRoutingRule(
                "direct", 1, false, domains = listOf("direct.example"), action = DesktopRoutingAction.DIRECT,
            )
            val block = direct.copy(
                id = "block", priority = 2, enabled = true, domains = listOf("block.example"),
                action = DesktopRoutingAction.BLOCK,
            )
            val target = socks("singbox")
            fun config(rule: DesktopRoutingRule) = SingboxPolicyTunConfig.build(
                policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(block, rule)),
                activeTarget = target,
            )

            val rules = JSONObject(config(direct)).getJSONObject("route").getJSONArray("rules").toString()
            assertTrue("block.example" in rules)
            assertTrue("direct.example" !in rules)
            val failure = assertThrows(IllegalArgumentException::class.java) { config(direct.copy(enabled = true)) }
            assertTrue(failure.message.orEmpty().contains("Direct routing is unavailable on Windows"))
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows policy rejects active process selectors but ignores disabled ones`() {
        val previous = System.setProperty("os.name", "Windows 11")
        try {
            val target = socks("singbox")
            val disabledProcessRule = DesktopRoutingRule(
                "disabled-process", 1, false, processNames = listOf("browser.exe"),
                action = DesktopRoutingAction.BLOCK,
            )
            val domainRule = DesktopRoutingRule(
                "domain", 2, true, domains = listOf("example.org"), action = DesktopRoutingAction.BLOCK,
            )
            val permitted = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(disabledProcessRule, domainRule)), target,
            )
            assertTrue("example.org" in permitted)
            assertTrue("browser.exe" !in permitted)

            val activeProcessRule = disabledProcessRule.copy(
                enabled = true, domains = listOf("example.org"),
            )
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.build(
                    DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(activeProcessRule)), target,
                )
            }
            assertTrue(failure.message.orEmpty().contains("cannot identify the originating application"))

            val source = JSONObject(build(target))
            source.getJSONObject("route").getJSONArray("rules").getJSONObject(0)
                .put("process_path_regex", JSONArray().put(".*browser.*"))
            val parseFailure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(source.toString(), target)
            }
            assertTrue(parseFailure.message.orEmpty().contains("cannot identify the originating application"))

            val warpTarget = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
            val warpRule = DesktopRoutingRule(
                "warp", 3, true, domains = listOf("warp.example"),
                action = DesktopRoutingAction.ENGINE, engineId = "warp",
            )
            val warpConfigWindows = SingboxPolicyTunConfig.parse(
                SingboxPolicyTunConfig.build(
                    DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(warpRule)),
                    target,
                    listOf(target, warpTarget),
                ),
                target,
                listOf(target, warpTarget),
            )
            val credentials = SocksCredentials("ozero-policy", "test-secret")
            val warpFailure = assertThrows(IllegalArgumentException::class.java) {
                warpConfigWindows.windowsHevSourceJson(23456, credentials)
            }
            assertTrue(warpFailure.message.orEmpty().contains("active WARP lease"))

            System.setProperty("os.name", "Linux")
            val warpConfig = SingboxPolicyTunConfig.build(
                DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, listOf(warpRule)),
                target,
                listOf(target, warpTarget),
            )
            System.setProperty("os.name", "Windows 11")
            val parsedWarpConfig = SingboxPolicyTunConfig.parse(warpConfig, target, listOf(target, warpTarget))
            val warpParseFailure = assertThrows(IllegalArgumentException::class.java) {
                parsedWarpConfig.windowsHevSourceJson(23456, credentials)
            }
            assertTrue(warpParseFailure.message.orEmpty().contains("active WARP lease"))
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `Windows HEV config replaces only the inbound with authenticated loopback SOCKS`() {
        val target = socks("singbox")
        val config = SingboxPolicyTunConfig.parse(build(target), target)
        val before = JSONObject(config.sourceJson)
        val credentials = SocksCredentials("ozero-policy", "random-test-secret")
        val after = JSONObject(config.windowsHevSourceJson(23456, credentials))
        val inbound = after.getJSONArray("inbounds").getJSONObject(0)

        assertEquals("socks", inbound.getString("type"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(23456, inbound.getInt("listen_port"))
        assertEquals("random-test-secret", inbound.getJSONArray("users").getJSONObject(0).getString("password"))
        assertEquals(before.getJSONObject("route").toString(), after.getJSONObject("route").toString())
        assertEquals(before.getJSONObject("dns").toString(), after.getJSONObject("dns").toString())
        assertEquals(before.getJSONArray("outbounds").toString(), after.getJSONArray("outbounds").toString())
        assertThrows(IllegalArgumentException::class.java) { config.windowsHevSourceJson(0, credentials) }
    }

    private fun assertPolicyCase(
        target: DesktopPolicyTunOutboundTarget,
        action: DesktopRoutingAction,
        expectedFinal: String,
        ipv6: Boolean,
    ) {
        val policy = DesktopRoutingPolicy(action, emptyList())
        fun buildConfig() = SingboxPolicyTunConfig.build(
            policy = policy,
            activeTarget = target,
            ipv6Enabled = ipv6,
            dnsServerAddress = "9.9.9.9",
        )

        fun checkConfig(json: String) {
            val config = SingboxPolicyTunConfig.parse(json, target, ipv6Enabled = ipv6)
            assertEquals(expectedFinal, JSONObject(json).getJSONObject("route").getString("final"))
            assertEquals(ipv6, config.ipv6Enabled)
            assertEquals("9.9.9.9", config.dnsServerAddress)
            assertEquals(
                // Real DNS uses the active engine for every default routing action.
                listOf("singbox.example"),
                config.upstreamHosts,
            )
        }

        System.setProperty("os.name", "Linux")
        val linuxJson = buildConfig()
        checkConfig(linuxJson)
        System.setProperty("os.name", "Windows 11")
        if (action == DesktopRoutingAction.DIRECT) {
            val rejectedBuild = assertThrows(IllegalArgumentException::class.java) { buildConfig() }
            val rejectedParse = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(linuxJson, target, ipv6Enabled = ipv6)
            }
            assertTrue(rejectedBuild.message.orEmpty().contains("Direct routing is unavailable on Windows"))
            assertEquals(rejectedBuild.message, rejectedParse.message)
        } else {
            checkConfig(buildConfig())
        }
    }

    private fun build(
        active: DesktopPolicyTunOutboundTarget,
        available: List<DesktopPolicyTunOutboundTarget> = listOf(active),
        dnsServerAddress: String = SingboxPolicyTunConfig.RESOLVE_DNS_ADDRESS,
    ) = SingboxPolicyTunConfig.build(
        policy = DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
        activeTarget = active,
        availableTargets = available,
        dnsServerAddress = dnsServerAddress,
    )

    private fun mutate(source: JSONObject, transform: JSONObject.() -> Unit): String =
        JSONObject(source.toString()).apply(transform).toString()

    private fun socks(
        id: String,
        upstreamHosts: List<String> = listOf("$id.example"),
        outboundType: String = "socks",
        supportsIpv6: Boolean = false,
    ): DesktopPolicyTunOutboundTarget = object : DesktopPolicyTunOutboundTarget {
        override val engineId = id
        override val upstreamHosts = upstreamHosts
        override val isBridge = false
        override val interfaceName: String? = null
        override val host = "127.0.0.1"
        override val port = 24000
        override val parentHelperLeaseId: String? = null
        override val supportsIpv6 = supportsIpv6

        override fun outboundJson() = JSONObject()
            .put("type", outboundType)
            .put("tag", "engine")
            .put("server", host)
            .put("server_port", port)
    }
}
