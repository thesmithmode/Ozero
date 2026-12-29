package ru.ozero.singboxconfig

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.EnterpriseVpnBean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.LocalProxyBean
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ManualProfileBoundaryTest {
    private fun enterprise() = EnterpriseVpnBean().apply {
        protocol = "ikev2"
        name = "Office"
        serverAddress = "192.0.2.1"
        serverPort = 500
        serverName = "vpn.example.org"
        username = "user"
        password = "password"
    }

    private fun tor() = LocalProxyBean().apply {
        protocol = "tor"
        serverAddress = "127.0.0.1"
        serverPort = 9050
    }

    @Test
    fun healthCheckIsPreservedOnlyInTheStoredEnterpriseProfile() {
        val bean = enterprise().apply { healthCheckUrl = "https://health.example.org:8443/generate_204" }
        val profile = JSONObject(EnterpriseVpnConfig.profile(bean))
        assertEquals(bean.healthCheckUrl, profile.getString("health_check_url"))
        val runtime = JSONObject(EnterpriseVpnConfig.build(bean, 3128, true, "u", "p"))
        assertFalse(runtime.has("health_check_url"))
    }

    @Test
    fun socksCredentialsEnforceByteLimitControlsAndUtf8RoundTrip() {
        val maximum = "я".repeat(127) + "a"
        val runtime = JSONObject(EnterpriseVpnConfig.build(enterprise(), 3128, true, maximum, "p"))
        val user = runtime.getJSONArray("inbounds").getJSONObject(0).getJSONArray("users").getJSONObject(0)
        assertEquals(maximum, user.getString("username"))
        for (invalid in listOf("a".repeat(256), "user\nname", "\uD800")) {
            assertFailsWith<IllegalArgumentException> {
                EnterpriseVpnConfig.build(enterprise(), 3128, true, invalid, "p")
            }
            assertFailsWith<IllegalArgumentException> {
                EnterpriseVpnConfig.build(enterprise(), 3128, true, "u", invalid)
            }
        }
    }

    @Test
    fun enterpriseBridgeValidatesPortsAndUsesTunnelDnsInBothModes() {
        for (port in listOf(0, 65536)) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildEnterpriseSocksBridgeConfig(port, null, null, true, "u", "p")
            }
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildEnterpriseSocksBridgeConfig(3128, port, null, true, "u", "p")
            }
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildEnterpriseSocksBridgeConfig(3128, null, port, true, "u", "p")
            }
        }
        for ((listen, probe) in listOf(3128 to null, null to 3128, 2080 to 2081)) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildEnterpriseSocksBridgeConfig(3128, listen, probe, true, "u", "p")
            }
        }
        for ((listen, probe) in listOf(null to 2081, 2080 to null)) {
            val config =
                JSONObject(ConfigBuilder.buildEnterpriseSocksBridgeConfig(3128, listen, probe, false, "u", "p"))
            val dns = config.getJSONObject("dns")
            assertEquals("ipv4_only", dns.getString("strategy"))
            val server = dns.getJSONArray("servers").getJSONObject(0)
            assertEquals("203.0.113.53", server.getString("server"))
            assertEquals("proxy", server.getString("detour"))
            val resolver = config.getJSONObject("route").getJSONObject("default_domain_resolver")
            assertEquals("dns-0", resolver.getString("server"))
            assertFalse(config.toString().contains("dns-local"))
        }
    }

    @Test
    fun localProxyRejectsConflictingAndOutOfRangePorts() {
        for ((listen, upstream) in listOf(0 to 9050, 65536 to 9050, 1080 to 0, 1080 to 65536, 9050 to 9050)) {
            assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildLocalProxyConfig(listen, upstream) }
        }
        val config = JSONObject(ConfigBuilder.buildLocalProxyConfig(1, 65535))
        assertEquals(1, config.getJSONArray("inbounds").getJSONObject(0).getInt("listen_port"))
        assertEquals(65535, config.getJSONArray("outbounds").getJSONObject(0).getInt("server_port"))
    }

    @Test
    fun localProfileRecoveryChecksTheExpectedProtocolAndProducesManualJson() {
        val bean = tor()
        val bytes = KryoSerializer.serialize(bean)
        val recovered =
            assertIs<RecoveryResult.Success>(PersistedProfileRecovery.recover(bytes, PersistedProtocol.LOCAL_PROXY))
        val json = JSONObject(recovered.json)
        assertEquals("tor", json.getString("type"))
        assertEquals(9050, json.getInt("port"))
        val mismatch =
            assertIs<RecoveryResult.Failure>(PersistedProfileRecovery.recover(bytes, PersistedProtocol.ENTERPRISE_VPN))
        assertEquals(RecoveryFailureCategory.PROTOCOL_MISMATCH, mismatch.category)
        assertTrue(PersistedProtocol.LOCAL_PROXY.matches(bean))
        assertFalse(PersistedProtocol.ENTERPRISE_VPN.matches(bean))
    }

    @Test
    fun authenticatedBridgeAcceptsLiteralResolversAndRejectsFallbacks() {
        val config = JSONObject(
            ConfigBuilder.buildLocalSocksBridgeConfig(
                3128,
                socksUsername = "u",
                socksPassword = "p",
                dnsServers = listOf(" 9.9.9.9 ", "https://[2001:4860:4860::8888]/dns-query", "::ffff:192.0.2.1"),
            ),
        )
        val dns = config.getJSONObject("dns")
        assertEquals(3, dns.getJSONArray("servers").length())
        assertEquals("9.9.9.9", dns.getJSONArray("servers").getJSONObject(0).getString("server"))
        assertEquals("2001:4860:4860::8888", dns.getJSONArray("servers").getJSONObject(1).getString("server"))
        assertEquals("::ffff:192.0.2.1", dns.getJSONArray("servers").getJSONObject(2).getString("server"))
        assertFalse(config.toString().contains("dns-local"))
        for (servers in listOf(
            listOf("9.9.9.9", ""),
            listOf("9.9.9.9", "2001:4860:4860::8888"),
        )) {
            assertFailsWith<IllegalArgumentException> {
                ConfigBuilder.buildLocalSocksBridgeConfig(
                    3128, dnsServers = servers, ipv6Enabled = false, socksUsername = "u", socksPassword = "p",
                )
            }
        }
        assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildLocalSocksBridgeConfig(
                3128, dnsServers = listOf("::ffff:192.000.2.1"), socksUsername = "u", socksPassword = "p",
            )
        }
    }

    @Test
    fun torRejectsInvalidOrDuplicateStartsWithoutChangingActivePort() = runTest {
        val session = TorSession(listener = { true }, check = { true })
        assertFailsWith<IllegalArgumentException> { session.start(tor().apply { serverPort = 0 }) }
        assertFailsWith<IllegalArgumentException> { session.start(tor().apply { protocol = "psiphon" }) }
        assertEquals(9050, session.start(tor()))
        assertFailsWith<IllegalStateException> { session.start(tor().apply { serverPort = 9051 }) }
        assertEquals(9050, session.port)
        assertTrue(session.isReady())
        session.stop()
        assertEquals(9051, session.start(tor().apply { serverPort = 9051 }))
        session.stop()
    }

    @Test
    fun torTreatsProbeExceptionsAsFailuresAndDoesNotProbeInvalidPorts() = runTest {
        val ports = mutableListOf<Int>()
        val session = TorSession(listener = { error("listener unavailable") }, check = {
            ports += it
            error("probe unavailable")
        })
        session.start(tor())
        assertFalse(session.isReady())
        assertFalse(session.verifyRoute(0))
        assertFalse(session.verifyRoute(65536))
        assertFalse(session.verifyRoute(1080))
        assertEquals(listOf(1080), ports)
        session.stop()
        assertFalse(session.verifyRoute(1080))
        assertEquals(listOf(1080), ports)
    }

    @Test
    fun malformedIpv6DnsFallsBackToLocalResolver() {
        val invalid = listOf(
            ":1:2", "1:2:", "1::2::3", "1:::2", "1:2:3:4:5:6:7:8:9",
            "::ffff:192.0.2.999", "fe80::1%eth0", "12345::1",
        )
        for (address in invalid) {
            val json = JSONObject("{" + dnsConfig(listOf(address), null, true).removeSuffix(",") + "}")
            val dns = json.getJSONObject("dns")
            assertEquals("dns-local", dns.getString("final"), address)
            assertEquals(1, dns.getJSONArray("servers").length(), address)
        }
    }
}
