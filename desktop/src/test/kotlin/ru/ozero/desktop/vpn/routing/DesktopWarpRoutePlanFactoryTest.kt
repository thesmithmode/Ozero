package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.tgwss.TelegramDestination
import ru.ozero.desktop.engines.warp.DesktopWarpProfile
import ru.ozero.desktop.engines.warp.DesktopWarpProfileResult

class DesktopWarpRoutePlanFactoryTest {
    @Test
    fun `disabled IPv6 rejects IPv6 peer and removes IPv6 tunnel settings`() {
        val dualStack = parseProfile().copy(
            interfaceAddressV6 = "2001:db8::2/128",
            allowedIps = listOf("0.0.0.0/0", "::/0"),
            dnsServers = listOf("1.1.1.1", "2001:db8::53"),
        )
        val ipv6Peer = dualStack.copy(peerEndpoint = "[2001:db8::1]:2408")
        assertThrows(IllegalArgumentException::class.java) {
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
    fun `Windows IPv4-only full tunnel route lease declares only exact Telegram routes for its adapter`() {
        val config = parseProfile().copy(
            interfaceAddressV6 = "",
            allowedIps = listOf("0.0.0.0/0"),
        )
        val plan = DesktopWarpRoutePlanFactory.create(config, linux = false).routePlan

        assertEquals(listOf("10.64.0.2/32"), plan.addresses)
        assertTrue(WindowsRouteSafety.isFullTunnel(plan))
        assertEquals(
            TelegramDestination.underlayAddresses().map { WarpTelegramRoute(plan.interfaceName, "$it/32") },
            plan.warpTelegramRoutes,
        )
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
        val config = parseProfile().copy(allowedIps = listOf("::/0"))

        val plan = DesktopWarpRoutePlanFactory.create(config, linux = true, egressOnly = true).routePlan

        assertTrue(plan.egressOnly)
        assertTrue(plan.tunnelRoutes.isEmpty())
    }

    @Test
    fun `egress plan rejects profiles without a complete address family route`() {
        val config = parseProfile().copy(allowedIps = listOf("10.0.0.0/8"))

        val failure = assertThrows(IllegalArgumentException::class.java) {
            DesktopWarpRoutePlanFactory.create(config, linux = true, egressOnly = true)
        }

        assertTrue(failure.message.orEmpty().contains("IPv4 or IPv6"))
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
