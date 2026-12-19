package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.enginewarp.WarpConfig

class DesktopWarpRoutePlanFactoryMatrixTest {
    @Test
    fun `mixed split tunnel prefixes stay narrow when both address families are present`() {
        val peer = config().copy(allowedIps = listOf("192.0.2.9/24", "2001:db8:1::7/48", "2001:db8:1::/48"))
        val plan = DesktopWarpRoutePlanFactory.create(peer, linux = true).routePlan
        assertEquals(listOf("192.0.2.0/24", "2001:db8:1::/48"), plan.tunnelRoutes)
        assertEquals(listOf("198.51.100.7/32"), plan.bypassRoutes)
    }

    @Test
    fun `peer endpoint matrix canonicalizes IPv4 IPv6 and inclusive port boundaries`() {
        val cases = listOf(
            "198.51.100.7:1" to "198.51.100.7:1",
            "[2001:0db8:0:0:0:0:0:7]:65535" to "[2001:db8::7]:65535",
        )

        cases.forEach { (input, expected) ->
            val result = DesktopWarpRoutePlanFactory.create(config().copy(peerEndpoint = input), linux = false)
            assertEquals(expected, result.config.peerEndpoint)
            assertEquals(listOf("1.1.1.1", "2606:4700:4700::1111"), result.config.dnsServers)
            assertEquals(1, result.routePlan.bypassRoutes.size)
            val hostPrefix = if (result.upstreamHosts.last().contains(':')) 128 else 32
            assertEquals("${result.upstreamHosts.last()}/$hostPrefix", result.routePlan.bypassRoutes.single())
        }
    }

    @Test
    fun `peer endpoint syntax and port matrix rejects before upstream resolution`() {
        val invalidEndpoints = listOf(
            "",
            " 198.51.100.7:2408",
            "198.51.100.7:2408 ",
            "2001:db8::7:2408",
            "[2001:db8::7]2408",
            "[]:2408",
            "[ ]:2408",
            "[2001: db8::7]:2408",
            "[2001:db8::7]",
            ":2408",
            "198.51.100.7",
            "[2001:db8::7]:0",
            "198.51.100.7:65536",
            "198.51.100.7:abc",
        )

        invalidEndpoints.forEach { endpoint ->
            assertThrows(
                IllegalArgumentException::class.java,
                { DesktopWarpRoutePlanFactory.create(config().copy(peerEndpoint = endpoint), linux = true) },
                endpoint,
            )
        }
    }

    @Test
    fun `LAN and egress route transitions preserve only the selected address families`() {
        val dualStack = config()
        val lanPlan = DesktopWarpRoutePlanFactory.create(dualStack, linux = true, bypassLan = true).routePlan
        assertTrue(lanPlan.bypassLan)
        assertTrue(lanPlan.tunnelRoutes.contains("2000::/3"))
        assertFalse(lanPlan.tunnelRoutes.contains("::/1"))

        val ipv4Only = config().copy(
            interfaceAddressV6 = "",
            allowedIps = listOf("0.0.0.0/0"),
        )
        val ipv4Lan = DesktopWarpRoutePlanFactory.create(ipv4Only, linux = true, bypassLan = true).routePlan
        assertFalse(ipv4Lan.tunnelRoutes.any { ':' in it })

        val ipv6Only = config().copy(
            interfaceAddressV4 = "",
            interfaceAddressV6 = "2606:4700:110:8a36::2/128",
            allowedIps = listOf("::/0"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(ipv6Only, linux = true, bypassLan = true)
        }
        val ipv6Egress = DesktopWarpRoutePlanFactory.create(ipv6Only, linux = true, egressOnly = true).routePlan
        assertTrue(ipv6Egress.egressOnly)
        assertTrue(ipv6Egress.tunnelRoutes.isEmpty())
        assertTrue(ipv6Egress.bypassRoutes.single().endsWith("/32"))
    }

    @Test
    fun `profile and generated interface validation reject missing or unsupported route inputs`() {
        val invalidConfigs = listOf(
            config().copy(dnsServers = emptyList()),
            config().copy(
                dnsServers = listOf(
                    "1.1.1.1",
                    "1.0.0.1",
                    "8.8.8.8",
                    "8.8.4.4",
                    "9.9.9.9",
                    "149.112.112.112",
                    "208.67.222.222",
                    "208.67.220.220",
                    "2606:4700:4700::1111",
                ),
            ),
            config().copy(dnsServers = listOf("resolver.example")),
            config().copy(interfaceAddressV4 = "", interfaceAddressV6 = ""),
            config().copy(allowedIps = emptyList()),
        )
        invalidConfigs.forEach { invalid ->
            assertThrows(IllegalArgumentException::class.java) {
                DesktopWarpRoutePlanFactory.create(invalid, linux = true)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(config(), linux = true, bypassLan = true, egressOnly = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(config(), linux = true, interfaceName = "ozero1234567890")
        }
        val exactMaximum = DesktopWarpRoutePlanFactory.create(
            config(),
            linux = true,
            interfaceName = "OZERO123456789",
        )
        assertEquals("OZERO123456789", exactMaximum.interfaceName)
        assertEquals(438, exactMaximum.routePlan.fwmark)
    }

    private fun config() = WarpConfig(
        privateKey = "private",
        peerPublicKey = "peer",
        peerEndpoint = "198.51.100.7:2408",
        interfaceAddressV4 = "10.64.0.2/32",
        interfaceAddressV6 = "fd00::2/128",
        dnsServers = listOf("1.1.1.1", "1.1.1.1", "2606:4700:4700::1111"),
        allowedIps = listOf("0.0.0.0/0", "::/0"),
    )
}
