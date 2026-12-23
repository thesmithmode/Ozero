package ru.ozero.desktop.engines.warp

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.DesktopLanRoutePolicy
import ru.ozero.desktop.vpn.routing.RoutePlan
import ru.ozero.desktop.vpn.routing.WarpTelegramRoute

class DesktopWarpWindowsSocksEligibilityMatrixTest {
    @Test
    fun `only complete IPv4 tunnel with IPv4 address and matching Telegram route is eligible`() {
        assertTrue(shouldEnableWindowsWarpSocks(plan()))
        assertFalse(shouldEnableWindowsWarpSocks(plan(addresses = listOf("fd00::2/128"))))
        assertFalse(shouldEnableWindowsWarpSocks(plan(tunnelRoutes = listOf("0.0.0.0/1"))))
        assertFalse(shouldEnableWindowsWarpSocks(plan(telegramRoutes = emptyList())))
        assertFalse(
            shouldEnableWindowsWarpSocks(
                plan(telegramRoutes = listOf(WarpTelegramRoute("ozero-other", "149.154.175.50/32"))),
            ),
        )
    }

    @Test
    fun `egress only and LAN bypass plans never expose unrestricted Windows WARP SOCKS`() {
        val egressOnly = plan(egressOnly = true)
        val bypassLan = plan(
            tunnelRoutes = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = false),
            bypassLan = true,
        )

        assertFalse(shouldEnableWindowsWarpSocks(egressOnly))
        assertFalse(shouldEnableWindowsWarpSocks(bypassLan))
    }

    @Test
    fun `IPv4 full tunnel remains eligible when unrelated IPv6 routes and addresses are present`() {
        val routePlan = plan(
            addresses = listOf("172.16.0.2/32", "fd00::2/128"),
            tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
        )

        assertTrue(shouldEnableWindowsWarpSocks(routePlan))
    }

    @Test
    fun `IPv6 default routes alone do not satisfy the IPv4 full tunnel requirement`() {
        assertFalse(
            shouldEnableWindowsWarpSocks(
                plan(
                    addresses = listOf("fd00::2/128"),
                    tunnelRoutes = listOf("::/1", "8000::/1"),
                ),
            ),
        )
    }

    @Test
    fun `one foreign Telegram route disqualifies the entire Windows lease regardless of order`() {
        val owned = WarpTelegramRoute("ozero-warp", "149.154.175.50/32")
        val foreign = WarpTelegramRoute("Ethernet", "149.154.175.51/32")
        for (routes in listOf(listOf(owned, foreign), listOf(foreign, owned))) {
            val failure = assertThrows(IllegalArgumentException::class.java) { plan(telegramRoutes = routes) }
            assertEquals("WARP Telegram route list is invalid", failure.message)

            // Exercise the eligibility guard if a caller changes a list after validation.
            val mutableRoutes = mutableListOf(owned)
            val validatedPlan = plan(telegramRoutes = mutableRoutes)
            mutableRoutes.clear()
            mutableRoutes.addAll(routes)
            assertFalse(shouldEnableWindowsWarpSocks(validatedPlan))
        }
        assertTrue(shouldEnableWindowsWarpSocks(plan(telegramRoutes = listOf(owned))))
    }

    private fun plan(
        addresses: List<String> = listOf("172.16.0.2/32"),
        tunnelRoutes: List<String> = listOf("0.0.0.0/1", "128.0.0.0/1"),
        bypassRoutes: List<String> = listOf("198.51.100.8/32"),
        egressOnly: Boolean = false,
        bypassLan: Boolean = false,
        telegramRoutes: List<WarpTelegramRoute> = listOf(
            WarpTelegramRoute("ozero-warp", "149.154.175.50/32"),
        ),
    ) = RoutePlan(
        interfaceName = "ozero-warp",
        addresses = addresses,
        mtu = 1280,
        fwmark = null,
        tunnelRoutes = if (egressOnly) emptyList() else tunnelRoutes,
        bypassRoutes = bypassRoutes,
        bypassLan = bypassLan,
        egressOnly = egressOnly,
        warpTelegramRoutes = telegramRoutes,
    )
}
