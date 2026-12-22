package ru.ozero.shared.routing

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.shared.routingui.DnsProvider

class RoutingNetworkHelpersTest {
    @Test
    fun `canonicalizes network boundaries without changing interface addresses`() {
        assertEquals("192.0.2.0/24", RoutingAddresses.network("192.0.2.129/24").prefix)
        assertEquals("192.0.2.129/24", RoutingAddresses.addressPrefix("192.0.2.129/24").prefix)
        assertEquals("0.0.0.0/0", RoutingAddresses.network("192.0.2.129/0").prefix)
        assertEquals("255.255.255.255/32", RoutingAddresses.network("255.255.255.255/32").prefix)
        assertEquals("2001:db8::/32", RoutingAddresses.network("2001:db8:abcd::1/32").prefix)
        assertEquals("::/0", RoutingAddresses.network("2001:db8::1/0").prefix)
        assertEquals("::1/128", RoutingAddresses.network("::1/128").prefix)
        assertEquals("1:0:0:2::3", RoutingAddresses.ip("1:0:0:2:0:0:0:3").literal)
        assertEquals("1::2:0:0:3:4", RoutingAddresses.ip("1:0:0:2:0:0:3:4").literal)
        assertEquals("1:2:3:4:5:6:7:8", RoutingAddresses.ip("1:2:3:4:5:6:7:8").literal)
        for (invalid in listOf("", " 1.2.3.4", "01.2.3.4", "256.2.3.4", "1.2.3", "fe80::1%eth0", "xyz::1")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.ip(invalid) }
        }
        for (invalid in listOf("1.2.3.4", "1.2.3.4/33", "::1/129", "::1/-1", "::1/1/2", "::1/1 ")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.network(invalid) }
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.addressPrefix(invalid) }
        }
    }

    @Test
    fun `domain and CIDR inputs reject addresses and malformed selectors`() {
        assertTrue(RoutingHostname.isNumericCandidate("123.45"))
        assertTrue(RoutingHostname.isNumericCandidate("2001:db8::1"))
        assertFalse(RoutingHostname.isNumericCandidate("example.org"))
        assertTrue(RoutingHostname.isValidAscii("a".repeat(63) + ".org"))
        for (host in listOf("", "a".repeat(64), "-a.org", "a-.org", "a..org", "é.org", "a b.org")) {
            assertFalse(RoutingHostname.isValidAscii(host))
        }
        assertEquals("example.org", RoutingConfigCodec.canonicalDomain(" .EXAMPLE.ORG. "))
        assertEquals("xn--bcher-kva.example", RoutingConfigCodec.canonicalDomain("bücher.example"))
        assertNull(RoutingConfigCodec.canonicalDomain("192.0.2.1"))
        assertNull(RoutingConfigCodec.canonicalDomain("bad..example"))
        assertEquals("192.0.2.0/24", RoutingConfigCodec.canonicalCidr(" 192.0.2.9/24 "))
        assertEquals("::1/128", RoutingConfigCodec.canonicalCidr("::1"))
        assertNull(RoutingConfigCodec.canonicalCidr("example.org"))
        assertNull(RoutingConfigCodec.canonicalCidr("::1/129"))
    }

    @Test
    fun `protected DoH requires exact endpoint and verified TLS`() {
        assertNull(DnsProvider.ENGINE.toSingboxServer("dns"))
        assertThrows(IllegalArgumentException::class.java) {
            DnsProvider.GOOGLE.toSingboxServer("dns", "engine", "tun0")
        }
        for (provider in DnsProvider.entries.filter { it != DnsProvider.ENGINE }) {
            val server = requireNotNull(provider.toSingboxServer("dns", detour = "engine"))
            assertTrue(provider.matchesSingboxServer(server))
            val bound = requireNotNull(provider.toSingboxServer("dns", bindInterface = "tun0"))
            assertTrue(provider.matchesSingboxServer(bound))
            fun mutated(change: JSONObject.() -> Unit) = JSONObject(server.toString()).apply(change)
            for (invalid in listOf(
                mutated { put("bind_interface", "eth0") },
                mutated { put("server_port", 443.5) },
                mutated { put("path", "/other") },
                mutated { put("server", "example.org") },
                mutated { getJSONObject("tls").put("insecure", true) },
                mutated { getJSONObject("tls").put("enabled", false) },
                mutated { remove("tls") },
            )) {
                assertFalse(provider.matchesSingboxServer(invalid))
            }
        }
    }

    @Test
    fun `DNS guards reject reordered modified and truncated prefixes`() {
        val rules = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "protected")
        SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "protected")
        val prefixed = JSONArray().put(JSONObject().put("action", "predefined"))
            .put(rules.getJSONObject(0)).put(rules.getJSONObject(1))
        SingboxPolicyDnsRules.requireQueryTypeGuards(prefixed, "protected", 1)
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "bad tag")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "other")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "protected", -1)
        }
        rules.getJSONObject(0).put("server", "direct")
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "protected")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SingboxPolicyDnsRules.requireQueryTypeGuards(JSONArray(), "protected")
        }
    }
}

class RoutingNetworkBoundaryMatrixTest {
    @Test
    fun `DNS guard validation rejects each malformed field`() {
        val changes = listOf<(JSONArray) -> Unit>(
            { it.put(0, JSONObject.NULL) },
            { it.put(1, JSONObject.NULL) },
            { it.getJSONObject(0).remove("query_type") },
            { it.getJSONObject(1).remove("query_type") },
            { it.getJSONObject(0).put("extra", true) },
            { it.getJSONObject(0).put("action", "route") },
            { it.getJSONObject(0).put("rcode", "NXDOMAIN") },
            { it.getJSONObject(0).put("query_type", JSONArray().put(65)) },
            { it.getJSONObject(0).put("query_type", JSONArray().put(64).put(64)) },
            { it.getJSONObject(0).put("query_type", JSONArray().put(65).put(65)) },
            { it.getJSONObject(1).put("extra", true) },
            { it.getJSONObject(1).put("invert", false) },
            { it.getJSONObject(1).put("action", "reject") },
            { it.getJSONObject(1).put("server", "other") },
            { it.getJSONObject(1).put("query_type", JSONArray().put("A")) },
            { it.getJSONObject(1).put("query_type", JSONArray().put("AAAA").put("AAAA")) },
            { it.getJSONObject(1).put("query_type", JSONArray().put("A").put("A")) },
        )
        for (change in changes) {
            val rules = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray(), "protected")
            change(rules)
            assertThrows(IllegalArgumentException::class.java) {
                SingboxPolicyDnsRules.requireQueryTypeGuards(rules, "protected")
            }
        }
        val original = JSONObject().put("server", "tail")
        val rules = SingboxPolicyDnsRules.withQueryTypeGuards(JSONArray().put(original), "protected")
        assertEquals("tail", rules.getJSONObject(2).getString("server"))
    }

    @Test
    fun `DNS providers reject malformed server properties`() {
        val provider = DnsProvider.GOOGLE
        val source = requireNotNull(provider.toSingboxServer("dns"))
        assertFalse(DnsProvider.ENGINE.matchesSingboxServer(source))
        val changes = listOf<(JSONObject) -> Unit>(
            { it.remove("server_port") },
            { it.put("server_port", "443") },
            { it.put("extra", true) },
            { it.put("detour", "engine").put("bind_interface", "tun0") },
            { it.put("type", "udp") },
            { it.getJSONObject("tls").put("server_name", "other.example") },
        )
        for (change in changes) {
            val server = JSONObject(source.toString())
            change(server)
            assertFalse(provider.matchesSingboxServer(server))
        }
    }

    @Test
    fun `address parser rejects invalid bounds octets and CIDR formatting`() {
        for (value in listOf("", " ", " 1.2.3.4/24", "1.2.3.4/24\u0000", "1.2.3.4/x")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.network(value) }
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.addressPrefix(value) }
        }
        for (value in listOf("1..2.3", "1.a.2.3", "1.999999999999999.2.3", "::ffff:192.0.2.1")) {
            assertThrows(IllegalArgumentException::class.java) { RoutingAddresses.ip(value) }
        }
        assertEquals("1::2:0:0:3:4", RoutingAddresses.ip("1:0:0:2:0:0:3:4").literal)
    }
}
