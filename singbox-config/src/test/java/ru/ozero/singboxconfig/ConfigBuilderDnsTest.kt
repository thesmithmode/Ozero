package ru.ozero.singboxconfig

import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigBuilderDnsTest {
    private fun bean() = VLESSBean().apply {
        uuid = "12345678-1234-1234-1234-123456789abc"
        serverAddress = "proxy.example.com"
        serverPort = 443
        type = "tcp"
        security = "none"
    }

    @Test
    fun `custom DNS servers are emitted into tun JSON`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("9.9.9.9", "https://dns.example/dns-query"),
        )

        assertContains(json, "\"server\":\"9.9.9.9\"")
        assertContains(json, "\"server\":\"dns.example\"")
        assertContains(json, "\"path\":\"/dns-query\"")
        assertContains(json, "\"type\":\"https\"")
        assertContains(json, "\"domain_resolver\":\"dns-local\"")
        assertContains(json, "\"tag\":\"dns-local\"")
        assertContains(json, "\"detour\":\"proxy\"")
        assertFalse(json.contains("https://dns.example/dns-query"))
    }

    @Test
    fun `tls DNS servers are emitted as host without URI scheme`() {
        val json = ConfigBuilder.buildSingboxConfig(bean(), dnsServers = listOf("tls://dns.example"))

        assertContains(json, "\"type\":\"tls\"")
        assertContains(json, "\"server\":\"dns.example\"")
        assertContains(json, "\"domain_resolver\":\"dns-local\"")
        assertFalse(json.contains("tls://dns.example"))
    }

    @Test
    fun `IP literal secure DNS does not add domain resolver`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("https://1.1.1.1/dns-query", "tls://8.8.8.8"),
        )

        assertContains(json, "\"server\":\"1.1.1.1\"")
        assertContains(json, "\"server\":\"8.8.8.8\"")
        assertContains(json, "\"default_domain_resolver\":\"dns-local\"")
        assertFalse(json.contains("\"domain_resolver\":\"dns-local\""))
    }

    @Test
    fun `secure DNS ports are emitted separately from server`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("tls://1.1.1.1:853", "https://dns.example:8443/dns-query"),
        )

        assertContains(json, "\"server\":\"1.1.1.1\",\"server_port\":853")
        assertContains(json, "\"server\":\"dns.example\",\"server_port\":8443")
        assertFalse(json.contains("1.1.1.1:853"))
        assertFalse(json.contains("dns.example:8443"))
    }

    @Test
    fun `chain hostname secure DNS uses Android local bootstrap`() {
        val json = ConfigBuilder.buildChainConfig(bean(), socksPort = 2080, dnsServers = listOf("tls://dns.example"))

        assertContains(json, "\"domain_resolver\":\"dns-local\"")
        assertContains(json, "\"tag\":\"dns-local\"")
        assertFalse(json.contains("dns-domain-resolver"))
    }

    @Test
    fun `route uses Android local DNS as domain resolver in every config shape`() {
        val tun = ConfigBuilder.buildSingboxConfig(bean(), dnsServers = listOf("8.8.8.8"))
        val chain = ConfigBuilder.buildChainConfig(bean(), socksPort = 2080, dnsServers = listOf("8.8.8.8"))
        val auto = ConfigBuilder.buildSingboxAutoConfig(listOf(bean()), dnsServers = listOf("8.8.8.8"))
        val probe = ConfigBuilder.buildProbeConfig(
            listOf(ConfigBuilder.ProbeTarget(bean(), 2081)),
            dnsServers = listOf("8.8.8.8"),
        )

        listOf(tun, chain, auto, probe).forEach { json ->
            assertContains(json, "\"default_domain_resolver\":\"dns-local\"")
            assertContains(json, "\"tag\":\"dns-local\"")
            assertContains(json, "\"auto_detect_interface\":true")
        }
    }

    @Test
    fun `empty DNS servers fall back to Android local DNS`() {
        val json = ConfigBuilder.buildSingboxConfig(bean(), dnsServers = emptyList())

        assertContains(json, "\"final\":\"dns-local\"")
        assertFalse(json.contains("\"tag\":\"dns-0\""))
    }

    @Test
    fun `invalid DNS servers fall back to Android local DNS`() {
        val json = ConfigBuilder.buildSingboxConfig(bean(), dnsServers = listOf("not a dns server"))

        assertContains(json, "\"final\":\"dns-local\"")
        assertFalse(json.contains("not a dns server"))
    }

    @Test
    fun `DNS parser supports UDP URI and bracketed IPv6`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("udp://9.9.9.9:53", "tls://[2001:4860:4860::8888]:853"),
        )

        assertContains(json, "\"type\":\"udp\",\"server\":\"9.9.9.9\",\"server_port\":53")
        assertContains(json, "\"type\":\"tls\",\"server\":\"2001:4860:4860::8888\",\"server_port\":853")
    }

    @Test
    fun `UDP hostname uses local bootstrap while UDP literal does not`() {
        val hostname = ConfigBuilder.buildSingboxConfig(bean(), dnsServers = listOf("udp://dns.example:53"))
        val literal = ConfigBuilder.buildSingboxConfig(bean(), dnsServers = listOf("udp://9.9.9.9:53"))

        assertContains(hostname, "\"domain_resolver\":\"dns-local\"")
        assertFalse(literal.contains("\"domain_resolver\":\"dns-local\""))
    }

    @Test
    fun `DNS parser rejects malformed IPv6 and accepts compressed IPv6`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("::::", "2001::db8::1", "2001:db8::1"),
        )

        assertFalse(json.contains("::::"))
        assertFalse(json.contains("2001::db8::1"))
        assertContains(json, "\"server\":\"2001:db8::1\"")
    }

    @Test
    fun `DNS parser accepts RFC IPv6 forms and rejects misplaced embedded IPv4`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf(
                "::",
                "::1",
                "::ffff:192.0.2.1",
                "2001:db8::192.0.2.1",
                "192.0.2.1::",
                "192.0.2.1::5",
                "1:2:3:4:5:6:7:8:9",
            ),
        )

        listOf("::", "::1", "::ffff:192.0.2.1", "2001:db8::192.0.2.1").forEach {
            assertContains(json, "\"server\":\"$it\"")
        }
        listOf("192.0.2.1::", "192.0.2.1::5", "1:2:3:4:5:6:7:8:9").forEach {
            assertFalse(json.contains(it))
        }
    }

    @Test
    fun `DNS parser rejects userinfo invalid ports and malformed URI`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf(
                "https://user@dns.example/dns-query",
                "tls://dns.example:70000",
                "https://[invalid/dns-query",
            ),
        )

        assertContains(json, "\"final\":\"dns-local\"")
        assertFalse(json.contains("dns.example"))
        assertFalse(json.contains("user"))
    }

    @Test
    fun `DNS parser ignores query and fragment while preserving DoH path`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("https://dns.example/custom?token=secret#fragment"),
        )

        assertContains(json, "\"server\":\"dns.example\"")
        assertContains(json, "\"path\":\"/custom\"")
        assertFalse(json.contains("secret"))
        assertFalse(json.contains("fragment"))
    }

    @Test
    fun `IPv6 off filters secure IPv6 endpoints`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf("https://[2001:4860:4860::8888]/dns-query", "tls://[2001:4860:4860::8844]"),
            ipv6Enabled = false,
        )

        assertContains(json, "\"final\":\"dns-local\"")
        assertFalse(json.contains("2001:4860"))
    }

    @Test
    fun `chain DNS routes plain DNS directly for bootstrap`() {
        val json = ConfigBuilder.buildChainConfig(bean(), socksPort = 2080, dnsServers = listOf("8.8.8.8"))

        assertContains(json, "\"type\":\"udp\"")
        assertContains(json, "\"server\":\"8.8.8.8\"")
        assertContains(json, "\"detour\":\"proxy\"")
        assertFalse(json.contains("\"address\""))
        assertFalse(json.contains("legacy DoH fallback"))
    }

    @Test
    fun `IPv6 DNS is filtered when IPv6 is disabled and preserved when enabled`() {
        val disabled = ConfigBuilder.buildChainConfig(
            bean(),
            socksPort = 2080,
            dnsServers = listOf("8.8.8.8", "2001:4860:4860::8888"),
            ipv6Enabled = false,
        )
        val enabled = ConfigBuilder.buildChainConfig(
            bean(),
            socksPort = 2080,
            dnsServers = listOf("8.8.8.8", "2001:4860:4860::8888"),
            ipv6Enabled = true,
        )

        assertContains(disabled, "\"server\":\"8.8.8.8\"")
        assertFalse(disabled.contains("2001:4860:4860::8888"))
        assertContains(disabled, "\"strategy\":\"ipv4_only\"")
        assertContains(enabled, "\"server\":\"2001:4860:4860::8888\"")
        assertFalse(enabled.contains("\"strategy\":\"ipv4_only\""))
    }

    @Test
    fun `plain DNS validator accepts address boundaries and rejects malformed literals`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf(
                "0.0.0.0",
                "255.255.255.255",
                "256.0.0.1",
                "1..2.3",
                "1.2.3.x",
                "1:2:3:4:5:6:7:8",
                "1:2:3:4:5:6:7:8:9",
                "12345:2:3:4:5:6:7:8",
                "gggg::1",
                "1::2::3",
                ":1:2:3:4:5:6:7",
                "1:2:3:4:5:6:7:",
                "fe80::1%eth0",
            ),
        )

        val servers = JSONObject(json).getJSONObject("dns").getJSONArray("servers")
        val serverAddresses = (0 until servers.length()).mapNotNull { index ->
            servers.optJSONObject(index)?.optString("server")?.takeIf(String::isNotBlank)
        }
        listOf("0.0.0.0", "255.255.255.255", "1:2:3:4:5:6:7:8").forEach { accepted ->
            assertTrue(accepted in serverAddresses, "valid literal should be retained: $accepted")
        }
        listOf(
            "256.0.0.1", "1..2.3", "1.2.3.x", "1:2:3:4:5:6:7:8:9", "12345:2:3:4:5:6:7:8",
            "gggg::1", "1::2::3", ":1:2:3:4:5:6:7", "1:2:3:4:5:6:7:", "fe80::1%eth0",
        ).forEach { malformed ->
            assertFalse(malformed in serverAddresses, "malformed literal should be ignored: $malformed")
        }
    }

    @Test
    fun `URI DNS accepts default HTTPS path and rejects unsupported schemes and invalid ports`() {
        val json = ConfigBuilder.buildSingboxConfig(
            bean(),
            dnsServers = listOf(
                "https://dns.example",
                "udp://dns.example:1",
                "tls://dns.example:65535",
                "tcp://dns.example:53",
                "https://dns.example:0/dns-query",
                "tls://dns.example:65536",
                "https://dns.example:-1/dns-query",
                "https:///missing-host",
            ),
        )

        assertContains(json, "\"type\":\"https\",\"server\":\"dns.example\",\"path\":\"/dns-query\"")
        assertContains(json, "\"type\":\"udp\",\"server\":\"dns.example\",\"server_port\":1")
        assertContains(json, "\"type\":\"tls\",\"server\":\"dns.example\",\"server_port\":65535")
        assertFalse(json.contains("tcp://"))
        assertFalse(json.contains("65536"))
        assertFalse(json.contains("missing-host"))
    }
}
