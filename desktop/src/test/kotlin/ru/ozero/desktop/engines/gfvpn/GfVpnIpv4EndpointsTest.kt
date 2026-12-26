package ru.ozero.desktop.engines.gfvpn

import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.core.SocksCredentials

class GfVpnIpv4EndpointsTest {
    @Test
    fun `slow DNS queue cannot crowd out a numeric fallback in another pack`() {
        val blocked = CountDownLatch(1)
        val resolver = GfVpnIpv4Endpoints(
            lookup = { _, _ ->
                blocked.await()
                emptyArray()
            },
            timeoutMillis = 100,
        )
        val domains = (1..16).map { "node$it.example" }
        val literals = listOf("192.0.2.7", "2001:db8::1", "192.0.2.09", "127.1", "999.1.2.3")
        try {
            assertEquals(mapOf("192.0.2.7" to listOf("192.0.2.7")), resolver.resolve(domains + literals))
        } finally {
            blocked.countDown()
        }
    }

    @Test
    fun `cancelled ranking neither probes another address nor publishes a late result`() {
        val node = GfVpnNode(GfVpnProtocol.TROJAN, "node", "node.example", 443, "fixture")
        val addresses = mapOf(node.host to listOf("192.0.2.1", "192.0.2.2"))
        for (lateResult in listOf(null, 10L)) {
            val attempted = mutableListOf<String>()
            val published = mutableListOf<String>()
            val probe = ipv4Probe(
                addresses,
                GfVpnLatencyProbe {
                    attempted += it.host
                    Thread.currentThread().interrupt()
                    lateResult
                },
            ) { _, address -> published += address }
            try {
                assertNull(probe.latencyMs(node))
                assertTrue(Thread.currentThread().isInterrupted)
            } finally {
                Thread.interrupted()
            }
            assertEquals(listOf("192.0.2.1"), attempted)
            assertTrue(published.isEmpty())
        }
    }

    @Test
    fun `resolution retains only IPv4 and skips unavailable endpoints`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val ipv6 = InetAddress.getByAddress(
            ByteArray(16).apply {
                this[0] = 0x20
                this[1] = 0x01
            },
        )
        val resolver = GfVpnIpv4Endpoints(lookup = { host, _ ->
            if (host == "unavailable.example") error("Unavailable")
            arrayOf(ipv6, ipv4)
        })

        val result = resolver.resolve(listOf("node.example", "2001:db8::1", "192.0.2.2", "unavailable.example"))

        assertEquals(mapOf("node.example" to listOf("192.0.2.1"), "192.0.2.2" to listOf("192.0.2.2")), result)
    }

    @Test
    fun `dial address preserves TLS names and transport headers`() {
        val node = GfVpnNode(GfVpnProtocol.VLESS, "node", "node.example", 443, "secret")
        val dial = node.withIpv4Address("192.0.2.1")
        assertEquals("192.0.2.1", dial.host)
        assertEquals("node.example", dial.sni)
        assertEquals("node.example", dial.hostHeader)
        assertEquals("node.example", node.host)

        val hysteria = node.copy(protocol = GfVpnProtocol.HYSTERIA2, hostHeader = "header.example")
        assertEquals("node.example", hysteria.withIpv4Address("192.0.2.1").sni)
        assertEquals("tls.example", node.copy(sni = "tls.example").withIpv4Address("192.0.2.1").sni)
    }

    @Test
    fun `Xray HTTP transport host falls back to SNI before the original address`() {
        val transports = listOf("ws" to "tls", "httpupgrade" to "tls", "xhttp" to "tls", "xhttp" to "reality")
        for ((network, security) in transports) {
            val node = GfVpnNode(
                GfVpnProtocol.VLESS, "node", "origin.example", 443, "secret",
                network = network, security = security, sni = "tls.example",
            )
            assertEquals("tls.example", node.withIpv4Address("192.0.2.1").hostHeader)
            val explicit = node.copy(hostHeader = "front.example")
            assertEquals("front.example", explicit.withIpv4Address("192.0.2.1").hostHeader)
            assertEquals("origin.example", node.copy(sni = "").withIpv4Address("192.0.2.1").hostHeader)
            assertEquals("origin.example", node.copy(security = "none").withIpv4Address("192.0.2.1").hostHeader)
        }
    }

    @Test
    fun `wireguard runtime uses tunnel DNS and excludes IPv6 when disabled`() {
        val node = GfVpnNode(
            GfVpnProtocol.WIREGUARD, "node", "192.0.2.1", 443, "secret",
            localAddresses = listOf("10.0.0.2/32", "2001:db8::2/128"),
        )
        val credentials = SocksCredentials("user", "password")
        val config = JSONObject(GfVpnRuntimeConfigs.build(node, 1080, credentials, false))
        val endpoint = config.getJSONArray("endpoints").getJSONObject(0)
        assertEquals(1, endpoint.getJSONArray("address").length())
        val allowed = endpoint.getJSONArray("peers").getJSONObject(0).getJSONArray("allowed_ips")
        assertEquals(1, allowed.length())
        assertEquals("0.0.0.0/0", allowed.getString(0))
        val dns = config.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertEquals(1, dns.getJSONArray("servers").length())
        assertEquals("wg", dns.getJSONArray("servers").getJSONObject(0).getString("detour"))
        assertEquals("udp", dns.getJSONArray("servers").getJSONObject(0).getString("type"))
        val dual = JSONObject(GfVpnRuntimeConfigs.build(node, 1080, credentials))
        assertEquals(2, dual.getJSONArray("endpoints").getJSONObject(0).getJSONArray("address").length())
        assertEquals(1, dual.getJSONObject("dns").getJSONArray("servers").length())
        val dualDns = dual.getJSONObject("dns")
        assertEquals("wg", dualDns.getJSONArray("servers").getJSONObject(0).getString("detour"))
        assertEquals("tunnel", dual.getJSONObject("route").getString("default_domain_resolver"))
        assertThrows(IllegalArgumentException::class.java) {
            GfVpnRuntimeConfigs.build(node.copy(localAddresses = listOf("2001:db8::2/128")), 1080, credentials, false)
        }
    }

    @Test
    fun `dual stack resolution retains both families without resolving numeric literals`() {
        val ipv4 = InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 1))
        val ipv6 = InetAddress.getByAddress(
            ByteArray(16).apply {
                this[0] = 0x20
                this[1] = 0x01
            },
        )
        val resolver = GfVpnIpv4Endpoints(
            lookup = { host, _ ->
                assertEquals("node.example", host)
                arrayOf(ipv4, ipv6)
            },
            ipv6Enabled = true,
        )
        val result = resolver.resolve(listOf("node.example", "2001:db8::1"))
        assertEquals(listOf(ipv4.hostAddress, ipv6.hostAddress), result["node.example"])
        assertEquals(1, result.getValue("2001:db8::1").size)
    }
}
