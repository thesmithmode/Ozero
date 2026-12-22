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
