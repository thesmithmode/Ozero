package ru.ozero.desktop.engines.masterdns

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class MasterDnsNetworkPlanTest {
    @Test
    fun `IPv4 plan filters IPv6 and expands exact bypasses without modifying settings`() {
        val settings = listOf("# resolvers", "[2001:db8::1]:53", "192.0.2.0/30:5300", "198.51.100.1:53")
        val plan = masterDnsNetworkPlan(settings, false)

        assertEquals(listOf("192.0.2.0/30:5300", "198.51.100.1:53"), plan.resolvers)
        assertEquals(listOf("192.0.2.0", "192.0.2.1", "192.0.2.2", "192.0.2.3", "198.51.100.1"), plan.upstreamHosts)
        assertEquals("[2001:db8::1]:53", settings[1])
    }

    @Test
    fun `hostname is resolved once and runtime and bypass use the same compatible addresses`() {
        val calls = mutableListOf<Pair<String, Boolean>>()
        val plan = masterDnsNetworkPlan(listOf("dns.example:5300"), false) { host, ipv6 ->
            calls += host to ipv6
            listOf("2001:db8::1", "192.0.2.1", "192.0.2.2")
        }

        assertEquals(listOf("dns.example" to false), calls)
        assertEquals(listOf("192.0.2.1:5300", "192.0.2.2:5300"), plan.resolvers)
        assertEquals(listOf("192.0.2.1", "192.0.2.2"), plan.upstreamHosts)
    }

    @Test
    fun `hostname resolution failure and IPv6-only answers fail closed`() {
        assertThrows(IllegalArgumentException::class.java) {
            masterDnsNetworkPlan(listOf("dns.example"), false) { _, _ -> error("offline") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            masterDnsNetworkPlan(listOf("dns.example"), false) { _, _ -> listOf("2001:db8::1") }
        }
    }

    @Test
    fun `dual stack hostname preserves port and brackets IPv6`() {
        val plan = masterDnsNetworkPlan(listOf("dns.example:53"), true) { _, _ ->
            listOf("2001:db8::1", "192.0.2.1")
        }
        assertEquals(listOf("[2001:db8::1]:53", "192.0.2.1:53"), plan.resolvers)
        assertEquals(listOf("2001:db8::1", "192.0.2.1"), plan.upstreamHosts)
    }

    @Test
    fun `dual stack plan retains IPv6 and rejects ranges that cannot be safely bypassed`() {
        val plan = masterDnsNetworkPlan(listOf("[2001:db8::1]:53", "192.0.2.1"), true)
        assertEquals(listOf("2001:db8::1", "192.0.2.1"), plan.upstreamHosts)
        assertThrows(IllegalArgumentException::class.java) { masterDnsNetworkPlan(listOf("2001:db8::1"), false) }
        assertThrows(IllegalArgumentException::class.java) { masterDnsNetworkPlan(listOf("192.0.0.0/16"), false) }
    }

    @Test
    fun `malformed resolver endpoints fail before a tunnel can change routes`() {
        val invalid = listOf(
            "[2001:db8::1", "[2001:db8::1]junk", "[2001:db8::1]:0",
            "192.0.2.1:65536", "192.0.2.1:abc", "192.0.2.01",
            "192.0.2.0/33", "192.0.2.0/23", "dns.example/24",
        )
        invalid.forEach { endpoint ->
            assertThrows(
                IllegalArgumentException::class.java,
                { masterDnsNetworkPlan(listOf(endpoint), true) { _, _ -> error("Unexpected lookup") } },
                endpoint,
            )
        }
    }

    @Test
    fun `resolved duplicates and incompatible families cannot create extra bypass routes`() {
        val plan = masterDnsNetworkPlan(listOf("dns.example:53", "192.0.2.1:53"), false) { _, _ ->
            listOf("192.0.2.1", "2001:db8::1", "192.0.2.1", "192.0.2.2")
        }
        assertEquals(listOf("192.0.2.1:53", "192.0.2.2:53", "192.0.2.1:53"), plan.resolvers)
        assertEquals(listOf("192.0.2.1", "192.0.2.2"), plan.upstreamHosts)
    }

    @Test
    fun `empty invalid and oversized resolver results fail closed`() {
        assertThrows(IllegalArgumentException::class.java) { masterDnsNetworkPlan(listOf("", "# none"), true) }
        assertThrows(IllegalArgumentException::class.java) {
            masterDnsNetworkPlan(listOf("dns.example"), true) { _, _ -> listOf("not-an-address") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            masterDnsNetworkPlan(listOf("dns.example"), true) { _, _ ->
                (0..256).map { "198.51.${it / 256}.${it % 256}" }
            }
        }
    }

    @Test
    fun `IPv6 CIDR bypasses cover exactly the requested subnet`() {
        val plan = masterDnsNetworkPlan(listOf("2001:db8::3/126"), true)
        assertEquals(listOf("2001:db8::3/126"), plan.resolvers)
        assertEquals(
            listOf("2001:db8::", "2001:db8::1", "2001:db8::2", "2001:db8::3"),
            plan.upstreamHosts,
        )
    }
}
