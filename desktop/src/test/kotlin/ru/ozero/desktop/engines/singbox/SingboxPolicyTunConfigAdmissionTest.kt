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
import ru.ozero.desktop.vpn.routing.DesktopRoutingRule
import ru.ozero.shared.routingui.DnsProvider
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
            mutate(valid) { remove("dns") },
            mutate(valid) { getJSONObject("dns").remove("servers") },
            mutate(valid) { getJSONObject("dns").put("servers", "bad") },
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

    @Test
    fun `policy binding rejects substituted SOCKS credentials`() {
        val base = socks("gfvpn")
        val target = object : DesktopPolicyTunOutboundTarget by base {
            override fun outboundJson() = base.outboundJson()
                .put("version", "5").put("username", "user").put("password", "secret")
        }
        val json = JSONObject(build(target))
        SingboxPolicyTunConfig.parse(json.toString(), target)
        json.getJSONArray("outbounds").getJSONObject(0).put("password", "different")
        assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(json.toString(), target) }
    }

    @Test
    fun `policy binding requires exact numeric MTU and endpoint ports`() {
        val target = socks("masque")
        val json = JSONObject(build(target))
        val fields = listOf(
            json.getJSONArray("inbounds").getJSONObject(0) to "mtu",
            json.getJSONArray("outbounds").getJSONObject(0) to "server_port",
            json.getJSONObject("dns").getJSONArray("servers").getJSONObject(1) to "server_port",
        )
        for ((entry, key) in fields) {
            val number = entry.getInt(key)
            entry.put(key, "$number.00000000000000000001".toBigDecimal())
            assertThrows(IllegalArgumentException::class.java) { SingboxPolicyTunConfig.parse(json.toString(), target) }
            entry.put(key, number)
        }
    }

    @Test
    fun `bridge target parsing validates interface route reservations resolver binding and IPv6 matrix`() {
        val bridge = DesktopPolicyTunBridgeTarget(
            engineId = "warp",
            interfaceName = "ozeroWarp1",
            upstreamHosts = listOf("engage.cloudflareclient.com"),
            supportsIpv6 = true,
        )
        val json = JSONObject(build(bridge))
        val valid = SingboxPolicyTunConfig.parse(json.toString(), bridge)
        assertEquals(listOf("engage.cloudflareclient.com"), valid.upstreamHosts)
        assertEquals(listOf(bridge.interfaceName), valid.permittedEgressInterfaces)
        assertEquals(listOf(SingboxPolicyTunConfig.BRIDGE_TABLE_INDEX_BASE), valid.bridgeRouteTables)

        val badBridgeConfigs = listOf(
            mutate(json) { getJSONArray("outbounds").getJSONObject(0).put("type", "socks") },
            mutate(json) {
                val outbound = getJSONArray("outbounds").getJSONObject(0)
                outbound.put("iproute2_table_index", outbound.getInt("iproute2_table_index") + 0.5)
            },
            mutate(json) {
                val outbound = getJSONArray("outbounds").getJSONObject(0)
                outbound.put("iproute2_rule_index", outbound.getInt("iproute2_rule_index") + 4294967296L)
            },
            mutate(json) { getJSONArray("outbounds").getJSONObject(0).put("interface", "eth0") },
            mutate(json) { getJSONArray("outbounds").getJSONObject(0).put("iproute2_table_index", 100) },
            mutate(json) { getJSONArray("outbounds").getJSONObject(0).remove("iproute2_rule_index") },
            mutate(json) {
                getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("bind_interface", "eth0")
            },
            mutate(json) {
                getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("detour", "engine")
            },
        )
        badBridgeConfigs.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(invalid, bridge)
            }
        }
    }

    @Test
    fun `admission rejects alternate direct egress and unprotected DNS interception`() {
        val targets = listOf(
            socks("masque", supportsIpv6 = true),
            DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1")),
        )
        for (target in targets) {
            for (ipv6Enabled in listOf(false, true)) {
                val sources = listOf(
                    SingboxPolicyTunConfig.build(
                        DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
                        target,
                        ipv6Enabled = ipv6Enabled,
                    ),
                    SingboxPolicyTunConfig.build(
                        RoutingConfig(privateDirect = false),
                        target,
                        ipv6Enabled = ipv6Enabled,
                    ),
                )
                for (source in sources) {
                    SingboxPolicyTunConfig.parse(source, target, ipv6Enabled = ipv6Enabled)
                    val original = JSONObject(source)
                    val unsafe = listOf(
                        mutate(original) { getJSONObject("route").remove("default_domain_resolver") },
                        mutate(original) { getJSONObject("route").put("default_domain_resolver", "direct") },
                        mutate(original) { getJSONObject("route").put("default_domain_resolver", "ozero-fakeip") },
                        mutate(original) { getJSONArray("outbounds").getJSONObject(0).put("detour", "direct") },
                        mutate(original) {
                            getJSONArray("outbounds").put(JSONObject().put("type", "direct").put("tag", "alternate"))
                            getJSONObject("route").put("final", "alternate")
                        },
                        mutate(original) {
                            getJSONArray("outbounds").put(JSONObject().put("type", "direct").put("tag", "alternate"))
                            getJSONObject("route").getJSONArray("rules").put(
                                JSONObject().put("action", "route").put("outbound", "alternate"),
                            )
                        },
                        mutate(original) {
                            getJSONObject("route").getJSONArray("rules").put(
                                0, JSONObject().put("action", "route").put("outbound", "direct"),
                            )
                        },
                        mutate(original) {
                            val rules = getJSONObject("route").getJSONArray("rules")
                            val offset = if (rules.getJSONObject(0).optString("action") == "sniff") 1 else 0
                            rules.getJSONObject(offset + 1).put("port", JSONArray().put(54))
                        },
                    )
                    unsafe.forEach { config ->
                        assertThrows(IllegalArgumentException::class.java) {
                            SingboxPolicyTunConfig.parse(config, target, ipv6Enabled = ipv6Enabled)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `reserved direct outbound rejects dial overrides`() {
        val target = socks("masque")
        val source = JSONObject(build(target))
        val overrides = listOf(
            "bind_interface" to "eth0",
            "override_address" to "192.0.2.1",
            "override_port" to 53,
            "detour" to "engine",
            "domain_resolver" to SingboxPolicyTunConfig.DIRECT_DNS_TAG,
        )
        for ((key, value) in overrides) {
            val invalid = mutate(source) { getJSONArray("outbounds").getJSONObject(1).put(key, value) }
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(invalid, target)
            }
            assertTrue(failure.message.orEmpty().contains("unmodified direct"), key)
        }
    }

    @Test
    @ResourceLock(Resources.SYSTEM_PROPERTIES)
    fun `Windows rejects direct DNS servers and dangling direct DNS rules while Linux permits explicit direct DNS`() {
        val previous = System.setProperty("os.name", "Linux")
        try {
            val target = socks("masque")
            val config = RoutingConfig(
                groups = listOf(
                    RoutingGroup(
                        "direct-dns", "Direct DNS", true, RoutingGroupAction.Auto,
                        RoutingGroupSources(domains = listOf("example.org")),
                        dnsMode = RoutingDnsMode.DIRECT,
                    ),
                ),
                privateDirect = false,
            )
            val source = SingboxPolicyTunConfig.build(config, target)
            SingboxPolicyTunConfig.parse(source, target)
            val noDirectServer = mutate(JSONObject(source)) {
                val servers = getJSONObject("dns").getJSONArray("servers")
                servers.remove(2)
            }
            System.setProperty("os.name", "Windows 11")
            for (invalid in listOf(source, noDirectServer)) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.parse(invalid, target)
                }
                assertTrue(failure.message.orEmpty().contains("Direct DNS is unavailable on Windows"))
            }
            val windowsSource = SingboxPolicyTunConfig.build(config, target)
            SingboxPolicyTunConfig.parse(windowsSource, target)
        } finally {
            if (previous == null) System.clearProperty("os.name") else System.setProperty("os.name", previous)
        }
    }

    @Test
    fun `protected DNS rejects altered provider endpoints TLS and fake ranges`() {
        val targets = listOf(
            socks("masque", supportsIpv6 = true),
            DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"), supportsIpv6 = true),
        )
        for (target in targets) {
            val source = JSONObject(
                SingboxPolicyTunConfig.build(
                    RoutingConfig(privateDirect = false, dnsProvider = DnsProvider.CLOUDFLARE),
                    target,
                ),
            )
            val cases: List<Pair<String, JSONObject.() -> Unit>> = listOf(
                "resolver" to {
                    getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("server", "8.8.8.8")
                },
                "resolver" to { getJSONObject("dns").getJSONArray("servers").getJSONObject(1).put("path", "/") },
                "resolver" to {
                    getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                        .getJSONObject("tls").put("enabled", false)
                },
                "resolver" to {
                    getJSONObject("dns").getJSONArray("servers").getJSONObject(1)
                        .getJSONObject("tls").put("server_name", "other.example")
                },
                "FakeIP" to {
                    getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
                        .put("inet4_range", "203.0.113.0/24")
                },
                "FakeIP" to {
                    getJSONObject("dns").getJSONArray("servers").getJSONObject(0)
                        .put("inet6_range", "2001:db8::/32")
                },
            )
            for ((reason, change) in cases) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    SingboxPolicyTunConfig.parse(mutate(source, change), target)
                }
                assertTrue(failure.message.orEmpty().contains(reason), "${target.engineId}: $reason")
            }
        }
    }

    @Test
    fun `route resolution and DNS guards cannot be moved behind policy decisions`() {
        val target = socks("masque", supportsIpv6 = true)
        val source = JSONObject(SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target))
        val realTag = SingboxPolicyTunConfig.ENGINE_DNS_TAG
        val cases: List<Pair<String, JSONObject.() -> Unit>> = listOf(
            "interception" to {
                val rules = getJSONObject("route").getJSONArray("rules")
                rules.put(0, JSONObject().put("action", "route").put("outbound", "engine"))
            },
            "resolution" to {
                getJSONObject("route").getJSONArray("rules").put(
                    JSONObject().put("action", "resolve").put("server", "ozero-direct-dns"),
                )
            },
            "resolution" to {
                val rules = getJSONObject("route").getJSONArray("rules")
                rules.put(JSONObject().put("action", "route").put("outbound", "engine"))
                rules.put(JSONObject().put("action", "resolve").put("server", realTag))
            },
            "require protected DNS resolution" to {
                getJSONObject("route").getJSONArray("rules").put(
                    JSONObject().put("action", "route").put("outbound", "engine")
                        .put("ip_cidr", JSONArray().put("203.0.113.0/24")),
                )
            },
            "query guards" to {
                getJSONObject("dns").getJSONArray("rules").getJSONObject(0).put("rcode", "NXDOMAIN")
            },
        )
        for ((reason, change) in cases) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(mutate(source, change), target)
            }
            assertTrue(failure.message.orEmpty().contains(reason), reason)
        }
    }

    @Test
    fun `IPv4 only DNS cannot admit altered AAAA guard or strategy`() {
        val target = socks("masque", supportsIpv6 = true)
        val source = JSONObject(
            SingboxPolicyTunConfig.build(RoutingConfig(privateDirect = false), target, ipv6Enabled = false),
        )
        val changes: List<JSONObject.() -> Unit> = listOf(
            { getJSONObject("dns").put("strategy", "prefer_ipv6") },
            { getJSONObject("dns").getJSONArray("rules").getJSONObject(0).put("rcode", "NXDOMAIN") },
            { getJSONObject("dns").getJSONArray("rules").getJSONObject(0).put("query_type", JSONArray().put("A")) },
            { getJSONObject("dns").getJSONArray("rules").getJSONObject(0).put("domain", JSONArray().put("x")) },
        )
        for (change in changes) {
            val failure = assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyTunConfig.parse(mutate(source, change), target, ipv6Enabled = false)
            }
            assertTrue(failure.message.orEmpty().contains("must suppress AAAA"))
        }
    }

    @Test
    fun `legacy builder rejects bridge without a protected DNS interface`() {
        val bridge = DesktopPolicyTunBridgeTarget("warp", "ozeroWarp1", listOf("192.0.2.1"))
        val missingInterface = object : DesktopPolicyTunOutboundTarget by bridge {
            override val interfaceName: String? = null
        }
        assertThrows(IllegalArgumentException::class.java) { build(missingInterface) }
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
