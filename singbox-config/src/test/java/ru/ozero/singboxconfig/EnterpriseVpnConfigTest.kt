package ru.ozero.singboxconfig

import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.TrojanBean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EnterpriseVpnConfigTest {
    @Test
    fun endpointDnsCrossesTheAuthenticatedSocksBridgeWithoutAnExternalResolver() {
        for (type in listOf("ikev2", "openconnect")) {
            val cli = JSONObject(EnterpriseVpnConfig.build(profile(type), 3128, true, "u", "p"))
            val route = cli.getJSONObject("route").getJSONArray("rules")
            val dnsRule = (0 until route.length()).map(route::getJSONObject)
                .single { it.optString("action") == "hijack-dns" }
            assertEquals("socks-in", dnsRule.getJSONArray("inbound").getString(0))
            assertEquals(53, dnsRule.getInt("port"))
            assertEquals("203.0.113.53/32", dnsRule.getJSONArray("ip_cidr").getString(0))
            val bridge = JSONObject(ConfigBuilder.buildEnterpriseSocksBridgeConfig(3128, 2080, null, true, "u", "p"))
            val dns = bridge.getJSONObject("dns")
            assertEquals(1, dns.getJSONArray("servers").length())
            val resolver = dns.getJSONArray("servers").getJSONObject(0)
            assertEquals("tcp", resolver.getString("type"))
            assertEquals("203.0.113.53", resolver.getString("server"))
            assertEquals("proxy", resolver.getString("detour"))
            assertFalse(bridge.toString().contains("9.9.9.9"))
        }
    }

    private fun profile(type: String = "ikev2") = EnterpriseVpnBean().apply {
        protocol = type
        name = "Office"
        serverAddress = "192.0.2.1"
        serverPort = if (type == "ikev2") 500 else 8443
        serverName = "vpn.example.org"
        username = "user"
        password = "p\"ass\\word"
    }

    @Test
    fun recoveryYieldsOnlyTheValidatedEndpointAndChecksProtocolId() {
        for (type in listOf("ikev2", "openconnect")) {
            val bean = profile(type)
            val bytes = KryoSerializer.serialize(bean)
            assertTrue(ConfigBuilder.isSupportedBean(bean))
            val recovered = assertIs<RecoveryResult.Success>(PersistedProfileRecovery.recover(bytes, 7))
            assertEquals(EnterpriseVpnConfig.profile(bean), recovered.json)
            val config = JSONObject(recovered.json)
            assertEquals(setOf("endpoints"), config.keys().asSequence().toSet())
            val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
            assertEquals("Office", endpoint.getString("tag"))
            assertFalse(endpoint.has("protect_path"))
            assertFalse(endpoint.has("external_auth_disabled"))
            assertFalse(endpoint.has("ipv6_disabled"))
            assertIs<RecoveryResult.Failure>(PersistedProfileRecovery.recover(bytes, 0))
        }
    }

    @Test
    fun runtimeUsesOnlyTheVerifiedEndpointAndTunnelProvidedResolvers() {
        for (type in listOf("ikev2", "openconnect")) {
            val bean = profile(type)
            val config = JSONObject(EnterpriseVpnConfig.build(bean, 3128, false, "local", "random", "@ozero-test"))
            assertTrue(config.getJSONObject("log").getBoolean("disabled"))
            assertFalse(config.has("outbounds"))
            assertEquals(1, config.getJSONArray("endpoints").length())
            val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
            assertEquals("vpn", endpoint.getString("tag"))
            assertEquals("@ozero-test", endpoint.getString("protect_path"))
            assertEquals(bean.username, endpoint.getString("username"))
            assertEquals(bean.password, endpoint.getString("password"))
            assertFalse(endpoint.has("system"))
            if (type == "ikev2") {
                assertEquals("ikev2-client", endpoint.getString("type"))
                assertEquals("192.0.2.1", endpoint.getString("server"))
                assertEquals(500, endpoint.getInt("server_port"))
                assertEquals(bean.serverName, endpoint.getString("remote_id"))
                assertFalse(endpoint.has("pre_shared_key"))
            } else {
                assertEquals("openconnect", endpoint.getString("type"))
                assertEquals("https://192.0.2.1:8443", endpoint.getString("server"))
                assertTrue(endpoint.getBoolean("external_auth_disabled"))
                assertTrue(endpoint.getBoolean("ipv6_disabled"))
                val tls = endpoint.getJSONObject("tls")
                assertEquals(setOf("server_name"), tls.keys().asSequence().toSet())
                assertEquals(bean.serverName, tls.getString("server_name"))
            }
            val route = config.getJSONObject("route")
            assertEquals("vpn", route.getString("final"))
            val rules = route.getJSONArray("rules")
            assertEquals("vpn", rules.getJSONObject(0).getJSONArray("inbound").getString(0))
            assertEquals("reject", rules.getJSONObject(0).getString("action"))
            assertEquals("hijack-dns", rules.getJSONObject(1).getString("action"))
            assertEquals(6, rules.getJSONObject(2).getInt("ip_version"))
            assertEquals("reject", rules.getJSONObject(2).getString("action"))
            val dns = config.getJSONObject("dns")
            assertEquals("ipv4_only", dns.getString("strategy"))
            assertEquals(1, dns.getJSONArray("servers").length())
            val resolver = dns.getJSONArray("servers").getJSONObject(0)
            assertEquals(type, resolver.getString("type"))
            assertEquals(dns.getString("final"), resolver.getString("tag"))
            assertEquals("vpn", resolver.getString("endpoint"))
            assertTrue(resolver.getBoolean("accept_default_resolvers"))
        }
    }

    @Test
    fun desktopListenerNeedsNoAndroidSocketAndCanUseIpv6OverTheVpn() {
        val config = JSONObject(EnterpriseVpnConfig.build(profile("openconnect"), 3128, true, "local", "random"))
        val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
        assertFalse(endpoint.has("protect_path"))
        assertTrue(endpoint.getBoolean("external_auth_disabled"))
        assertFalse(endpoint.optBoolean("ipv6_disabled"))
        assertFalse(config.getJSONObject("dns").has("strategy"))
        assertEquals(2, config.getJSONObject("route").getJSONArray("rules").length())
    }

    @Test
    fun localBridgeAuthenticatesToOneLoopbackListenerAndNeverBootstrapsThroughLocalDns() {
        val secret = "pass\"word"
        val config = JSONObject(EnterpriseVpnConfig.build(profile(), 3128, true, "local", secret))
        assertEquals(1, config.getJSONArray("inbounds").length())
        val inbound = config.getJSONArray("inbounds").getJSONObject(0)
        assertEquals("socks", inbound.getString("type"))
        assertEquals("127.0.0.1", inbound.getString("listen"))
        assertEquals(3128, inbound.getInt("listen_port"))
        val user = inbound.getJSONArray("users").getJSONObject(0)
        assertEquals("local", user.getString("username"))
        assertEquals(secret, user.getString("password"))
        for (port in listOf(null, 1080)) {
            val bridge = ConfigBuilder.buildLocalSocksBridgeConfig(
                3128,
                listenPort = port,
                socksUsername = "local",
                socksPassword = secret,
                dnsServers = listOf("9.9.9.9"),
            )
            val json = JSONObject(bridge)
            val outbound = json.getJSONArray("outbounds").getJSONObject(0)
            assertEquals("local", outbound.getString("username"))
            assertEquals(secret, outbound.getString("password"))
            assertFalse(bridge.contains("dns-local"))
            val dns = json.getJSONObject("dns")
            assertEquals("dns-0", dns.getString("final"))
            assertEquals("dns-0", json.getJSONObject("route").getString("default_domain_resolver"))
            assertEquals("proxy", dns.getJSONArray("servers").getJSONObject(0).getString("detour"))
        }
    }

    @Test
    fun malformedRuntimeOptionsAndUnsafeServersFailClosed() {
        assertFailsWith<IllegalArgumentException> { EnterpriseVpnConfig.build(profile(), 3128) }
        for (port in listOf(0, 65536)) {
            assertFailsWith<IllegalArgumentException> { EnterpriseVpnConfig.build(profile(), port, true, "u", "p") }
        }
        for (path in listOf("", "/tmp/foreign", "@foreign", "@ozero-../x", "@ozero-" + "x".repeat(101))) {
            assertFailsWith<IllegalArgumentException> {
                EnterpriseVpnConfig.build(profile(), 3128, true, "u", "p", path)
            }
        }
        for ((user, password) in listOf("u" to "", "" to "p", "u" to " ", "u" to "я".repeat(128))) {
            assertFailsWith<IllegalArgumentException> {
                EnterpriseVpnConfig.build(profile(), 3128, true, user, password)
            }
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildLocalSocksBridgeConfig(3128, socksUsername = user, socksPassword = password)
            }
        }
        val unsafeResolvers = listOf(
            emptyList(),
            listOf("invalid"),
            listOf("9.9.9.9", "invalid"),
            listOf("009.9.9.9"),
            listOf("https://dns.example.org/dns-query"),
        )
        for (servers in unsafeResolvers) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildLocalSocksBridgeConfig(
                    3128,
                    socksUsername = "u",
                    socksPassword = "p",
                    dnsServers = servers,
                )
            }
        }
        val invalid = profile().apply { serverName = "" }
        assertFalse(ConfigBuilder.isSupportedBean(invalid))
        assertFailsWith<IllegalArgumentException> { EnterpriseVpnConfig.profile(invalid) }
        assertFailsWith<IllegalArgumentException> { EnterpriseVpnConfig.build(invalid, 3128, true, "u", "p") }
    }

    @Test
    fun automaticSelectionSkipsManualProfilesAndGenericProbesAndChainsRejectThem() {
        val manual = profile()
        val proxy = TrojanBean().apply {
            serverAddress = "proxy.example.org"
            serverPort = 443
            password = "normal"
        }
        val mixed = listOf(manual, proxy)
        assertEquals(ConfigBuilder.buildSingboxAutoConfig(listOf(proxy)), ConfigBuilder.buildSingboxAutoConfig(mixed))
        assertEquals(
            ConfigBuilder.buildAutoChainConfig(listOf(proxy), 1080),
            ConfigBuilder.buildAutoChainConfig(mixed, 1080),
        )
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildSingboxAutoConfig(listOf(manual)) }
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildSingboxConfig(manual) }
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildChainConfig(manual, 1080) }
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildProfileChainConfig(manual, listOf(proxy)) }
        assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildProfileChainConfig(proxy, listOf(manual)) }
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildProbeConfig(listOf(ConfigBuilder.ProbeTarget(manual, 1080)))
        }
    }
}
