package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.warp.hasFullWarpSocksIpv6Capability
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult
import java.net.InetAddress

class DesktopWarpRoutePlanFactoryTest {
    @Test
    fun `linux hostname retries only resolved peers at the same port`() {
        val config = parseProfile().copy(peerEndpoint = "warp.example:2408")
        val resolver = UpstreamBypassResolver(lookup = {
            arrayOf(
                InetAddress.getByName("198.51.100.1"),
                InetAddress.getByName("198.51.100.2"),
            )
        })
        val linux = DesktopWarpRoutePlanFactory.createWithResolver(
            config, resolver, DesktopWarpRoutePlanFactory.Options(true),
        )
        assertEquals(listOf("198.51.100.1:2408", "198.51.100.2:2408"), linux.peerEndpointCandidates)
        assertEquals("198.51.100.1:2408", linux.config.peerEndpoint)
        assertEquals(
            emptyList<String>(),
            DesktopWarpRoutePlanFactory.createWithResolver(
                config, resolver, DesktopWarpRoutePlanFactory.Options(linux = false, egressOnly = true),
            ).peerEndpointCandidates,
        )
        val numeric = DesktopWarpRoutePlanFactory.createWithResolver(
            config.copy(peerEndpoint = "198.51.100.1:2408"), resolver, DesktopWarpRoutePlanFactory.Options(true),
        )
        assertEquals(emptyList<String>(), numeric.peerEndpointCandidates)
        assertEquals(listOf("198.51.100.1"), numeric.upstreamHosts)
    }

    @Test
    fun `linux policy attachment uses only this generation's admitted numeric peers`() {
        val profile = parseProfile().copy(peerEndpoint = "warp.example:2408")
        var lookups = 0
        val resolver = UpstreamBypassResolver(lookup = {
            lookups++
            if (lookups > 1) error("DNS changed or became unavailable")
            (1..6).map { InetAddress.getByName("198.51.100.$it") }.toTypedArray()
        })
        val first = DesktopWarpRoutePlanFactory.createWithResolver(
            profile, resolver, DesktopWarpRoutePlanFactory.Options(linux = true, egressOnly = true),
        )
        assertEquals(4, first.upstreamHosts.size)
        assertEquals(first.routePlan.bypassRoutes, resolver.resolve(first.upstreamHosts, false))
        assertEquals(first.upstreamHosts.map { "$it:2408" }, first.peerEndpointCandidates)
        assertEquals(1, lookups)
        assertThrows(RouteConfigurationException::class.java) {
            DesktopWarpRoutePlanFactory.createWithResolver(
                profile, resolver, DesktopWarpRoutePlanFactory.Options(linux = true, egressOnly = true),
            )
        }
        val replacement = UpstreamBypassResolver(lookup = { arrayOf(InetAddress.getByName("203.0.113.17")) })
        val second = DesktopWarpRoutePlanFactory.createWithResolver(
            profile, replacement, DesktopWarpRoutePlanFactory.Options(linux = true, egressOnly = true),
        )
        assertEquals(listOf("203.0.113.17"), second.upstreamHosts)
        assertEquals(listOf("203.0.113.17/32"), second.routePlan.bypassRoutes)
        assertEquals(first.routePlan.bypassRoutes, resolver.resolve(first.upstreamHosts, false))
    }

    @Test
    fun `linux dual stack policy retains precisely the helper candidate set`() {
        val profile = parseProfile().copy(
            peerEndpoint = "warp.example:2408",
            interfaceAddressV6 = "2001:db8::2/128",
            allowedIps = listOf("0.0.0.0/0", "::/0"),
        )
        val resolver = UpstreamBypassResolver(lookup = {
            arrayOf(InetAddress.getByName("198.51.100.1"), InetAddress.getByName("2001:db8::1"))
        })
        val plan = DesktopWarpRoutePlanFactory.createWithResolver(
            profile, resolver, DesktopWarpRoutePlanFactory.Options(linux = true, egressOnly = true),
        )
        assertEquals(plan.routePlan.bypassRoutes.toSet(), resolver.resolve(plan.upstreamHosts, true).toSet())
        val endpoints = plan.routePlan.bypassRoutes.map { route ->
            val address = route.substringBeforeLast('/')
            if (':' in address) "[$address]:2408" else "$address:2408"
        }
        assertEquals(endpoints.toSet(), plan.peerEndpointCandidates.toSet())
    }

    @Test
    fun `peer lookup selects the resolver for the enabled address families`() {
        val resolver = UpstreamBypassResolver(
            scopedLookup = { _, _ -> arrayOf(InetAddress.getByName("2001:db8::1")) },
            ipv4Lookup = { _, _ -> arrayOf(InetAddress.getByName("198.51.100.1")) },
        )

        assertEquals(
            listOf("198.51.100.1/32"),
            DesktopWarpRoutePlanFactory.resolvePeer("example.org", false, resolver),
        )
        assertEquals(
            listOf("2001:db8::1/128"),
            DesktopWarpRoutePlanFactory.resolvePeer("example.org", true, resolver),
        )
        assertThrows(RouteConfigurationException::class.java) {
            DesktopWarpRoutePlanFactory.resolvePeer("2001:db8::1", false, resolver)
        }
    }

    @Test
    fun `disabled IPv6 rejects IPv6 peer and removes IPv6 tunnel settings`() {
        val dualStack = parseProfile().copy(
            interfaceAddressV6 = "2001:db8::2/128",
            allowedIps = listOf("0.0.0.0/0", "::/0"),
            dnsServers = listOf("1.1.1.1", "2001:db8::53"),
        )
        val ipv6Peer = dualStack.copy(peerEndpoint = "[2001:db8::1]:2408")
        assertThrows(RouteConfigurationException::class.java) {
            DesktopWarpRoutePlanFactory.create(ipv6Peer, linux = true, ipv6Enabled = false)
        }
        val enabled = DesktopWarpRoutePlanFactory.create(ipv6Peer, linux = true, ipv6Enabled = true)
        assertEquals("[2001:db8::1]:2408", enabled.config.peerEndpoint)
        assertEquals(listOf("2001:db8::1/128"), enabled.routePlan.bypassRoutes)

        listOf(true, false).forEach { linux ->
            val disabled = DesktopWarpRoutePlanFactory.create(dualStack, linux = linux, ipv6Enabled = false)
            assertEquals("", disabled.config.interfaceAddressV6)
            assertEquals(listOf("0.0.0.0/0"), disabled.config.allowedIps)
            assertEquals(listOf("1.1.1.1"), disabled.config.dnsServers)
            assertEquals(listOf("10.64.0.2/32"), disabled.routePlan.addresses)
            assertTrue(disabled.routePlan.tunnelRoutes.none { ':' in it })
            assertEquals(listOf("198.51.100.1/32"), disabled.routePlan.bypassRoutes)
        }
    }

    @Test
    fun `Windows IPv4-only full tunnel route lease does not inject retired destination routes`() {
        val config = parseProfile().copy(
            interfaceAddressV6 = "",
            allowedIps = listOf("0.0.0.0/0"),
        )
        val plan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertEquals(listOf("10.64.0.2/32"), plan.addresses)
        assertTrue(WindowsRouteSafety.isFullTunnel(plan))
        assertTrue(plan.warpTelegramRoutes.isEmpty())
    }

    @Test
    fun `Windows IPv6-only full tunnel does not declare IPv4 Telegram SOCKS routes`() {
        val config = parseProfile().copy(
            interfaceAddressV4 = "",
            interfaceAddressV6 = "2606:4700:110:8a36::2/128",
            allowedIps = listOf("::/0"),
        )
        val plan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertEquals(listOf("2606:4700:110:8a36::2/128"), plan.addresses)
        assertTrue(WindowsRouteSafety.isFullTunnel(plan))
        assertTrue(plan.warpTelegramRoutes.isEmpty())
    }

    @Test
    fun `egress plans accept generated IPv4 only profiles on Linux and Windows`() {
        val config = parseProfile().copy(
            interfaceAddressV6 = "",
            allowedIps = listOf("0.0.0.0/0"),
        )

        val linuxPlan = DesktopWarpRoutePlanFactory.create(config, linux = true, egressOnly = true).routePlan
        val windowsPlan = DesktopWarpRoutePlanFactory.create(config, linux = false, egressOnly = true).routePlan

        listOf(linuxPlan, windowsPlan).forEach { plan ->
            assertTrue(plan.egressOnly)
            assertTrue(plan.tunnelRoutes.isEmpty())
            assertEquals(listOf("10.64.0.2/32"), plan.addresses)
            assertEquals(listOf("198.51.100.1/32"), plan.bypassRoutes)
        }
        assertEquals(438, linuxPlan.fwmark)
        assertNull(windowsPlan.fwmark)
    }

    @Test
    fun `egress plan accepts IPv6 only when the peer routes cover that family`() {
        val config = parseProfile().copy(interfaceAddressV6 = "fd00::2/128", allowedIps = listOf("::/0"))

        val plan = DesktopWarpRoutePlanFactory.create(config, linux = true, egressOnly = true).routePlan

        assertTrue(plan.egressOnly)
        assertTrue(plan.tunnelRoutes.isEmpty())
    }

    @Test
    fun `Linux egress SOCKS IPv6 capability follows complete peer routes not the empty system routing lease`() {
        val config = parseProfile().copy(
            interfaceAddressV6 = "fd00::2/128", allowedIps = listOf("0.0.0.0/0", "::/0"),
        )
        val cases = listOf(
            Triple(listOf("0.0.0.0/0", "::/0"), true, true),
            Triple(listOf("0.0.0.0/0", "::/1", "8000::/1"), true, true),
            Triple(listOf("::/0"), true, true),
            Triple(listOf("0.0.0.0/0", "::/1"), true, false),
            Triple(listOf("0.0.0.0/0"), true, false),
            Triple(listOf("0.0.0.0/0", "::/0"), false, false),
        )
        for ((allowed, enabled, expected) in cases) {
            val resolved = DesktopWarpRoutePlanFactory.create(
                config.copy(allowedIps = allowed), linux = true, egressOnly = true, ipv6Enabled = enabled,
            )
            assertTrue(resolved.routePlan.egressOnly)
            assertTrue(resolved.routePlan.tunnelRoutes.isEmpty())
            assertEquals(expected, hasFullWarpSocksIpv6Capability(resolved, linux = true, ipv6Enabled = enabled))
        }
        val noIpv6Address = DesktopWarpRoutePlanFactory.create(
            config.copy(interfaceAddressV6 = "", allowedIps = listOf("0.0.0.0/0", "::/0")),
            linux = true, egressOnly = true,
        )
        assertFalse(hasFullWarpSocksIpv6Capability(noIpv6Address, linux = true, ipv6Enabled = true))
        val windows = DesktopWarpRoutePlanFactory.create(config, linux = false, egressOnly = true, ipv6Enabled = true)
        assertFalse(hasFullWarpSocksIpv6Capability(windows, linux = false, ipv6Enabled = true))
        val normal = DesktopWarpRoutePlanFactory.create(config, linux = true)
        assertTrue(hasFullWarpSocksIpv6Capability(normal, linux = true, ipv6Enabled = true))
    }

    @Test
    fun `egress plan rejects profiles without a complete address family route`() {
        val config = parseProfile().copy(allowedIps = listOf("10.0.0.0/8"))

        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(config, linux = true, egressOnly = true)
        }

        assertTrue(failure.message.orEmpty().contains("IPv4 or IPv6"))
    }

    @Test
    fun `egress requires an address in each advertised fully routed family`() {
        val config = parseProfile().copy(interfaceAddressV6 = "fd00::2/128")
        val ipv4AddressOnly = config.copy(interfaceAddressV6 = "", allowedIps = listOf("::/0"))
        val ipv6AddressOnly = config.copy(interfaceAddressV4 = "", allowedIps = listOf("0.0.0.0/0"))
        for (invalid in listOf(ipv4AddressOnly, ipv6AddressOnly)) {
            assertThrows(IllegalArgumentException::class.java) {
                DesktopWarpRoutePlanFactory.create(invalid, linux = true, egressOnly = true)
            }
        }
        val ipv4 = "10.64.0.2/32"
        val ipv6 = "fd00::2/128"
        val cases = listOf(
            Triple(listOf("0.0.0.0/0"), true, listOf(ipv4)),
            Triple(listOf("0.0.0.0/0", "::/1"), true, listOf(ipv4)),
            Triple(listOf("::/1", "8000::/1"), true, listOf(ipv6)),
            Triple(listOf("0.0.0.0/0", "::/0"), true, listOf(ipv4, ipv6)),
            Triple(listOf("0.0.0.0/0", "::/0"), false, listOf(ipv4)),
            Triple(listOf("::/0"), false, emptyList()),
        )
        for ((routes, ipv6Enabled, expected) in cases) {
            val candidate = config.copy(allowedIps = routes)
            assertEquals(expected, DesktopWarpRoutePlanFactory.egressAddresses(candidate, ipv6Enabled))
            for (linux in listOf(true, false)) {
                if (expected.isEmpty()) {
                    assertThrows(IllegalArgumentException::class.java) {
                        DesktopWarpRoutePlanFactory.create(
                            candidate, linux, egressOnly = true, ipv6Enabled = ipv6Enabled,
                        )
                    }
                } else {
                    val plan = DesktopWarpRoutePlanFactory.create(
                        candidate, linux, egressOnly = true, ipv6Enabled = ipv6Enabled,
                    )
                    assertTrue(plan.routePlan.egressOnly)
                }
            }
        }
    }

    @Test
    fun `Windows validates only routed families after the IPv6 preference is applied`() {
        val mixed = parseProfile().copy(
            interfaceAddressV6 = "fd00::2/128",
            allowedIps = listOf("0.0.0.0/0", "2001:db8::/32"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(mixed, linux = false)
        }
        val v4 = DesktopWarpRoutePlanFactory.create(mixed, linux = false, ipv6Enabled = false)
        assertEquals(listOf("0.0.0.0/0"), v4.config.allowedIps)
        assertTrue(WindowsRouteSafety.isFullIPv4Tunnel(v4.routePlan))
        val v6 = mixed.copy(interfaceAddressV4 = "", allowedIps = listOf("::/0"))
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(v6, linux = false, ipv6Enabled = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(v6, linux = false, bypassLan = true)
        }
    }

    private fun parseProfile() = when (
        val parsed = DesktopWarpProfile.parse(
            """
            [Interface]
            PrivateKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            Address = 10.64.0.2/32
            DNS = 1.1.1.1

            [Peer]
            PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=
            AllowedIPs = 0.0.0.0/0
            Endpoint = 198.51.100.1:2408
            """.trimIndent(),
        )
    ) {
        is DesktopWarpProfileResult.Parsed -> parsed.profile.config
        else -> error("Test WARP profile must parse")
    }
}
