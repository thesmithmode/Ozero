package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.engines.singbox.DesktopPolicyTunBridgeTarget
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunConfig
import ru.ozero.desktop.engines.singbox.SingboxPolicyTunRunner

class PolicyFakeIpBypassTest {
    private val target = DesktopPolicyTunBridgeTarget("WARP", "ozero-warp", listOf("endpoint.test"))
    private val source = SingboxPolicyTunConfig.build(
        DesktopRoutingPolicy(DesktopRoutingAction.ENGINE, emptyList()),
        target,
    )

    @Test
    fun `reconnect rejects a synthetic DNS answer and a subsequent clean answer replaces the old bypass`() {
        val config = SingboxPolicyTunConfig.parse(source, target, bypassLan = true)
        val replies = ArrayDeque(listOf("203.0.113.17", "198.18.0.42", "203.0.113.19"))
        val resolver = UpstreamBypassResolver(lookup = { arrayOf(InetAddress.getByName(replies.removeFirst())) })
        fun connect() = SingboxPolicyTunRunner.policyRoutePlan(
            config,
            resolver.resolve(config.upstreamHosts),
            true,
            false,
        )
        val previous = connect()
        assertEquals(listOf("203.0.113.17/32"), previous.bypassRoutes)
        val conflict = assertThrows(IllegalArgumentException::class.java) { connect() }
        assertTrue(conflict.message.orEmpty().contains("FakeIP"))
        assertEquals(listOf("203.0.113.19/32"), connect().bypassRoutes)
        assertEquals(listOf("203.0.113.17/32"), previous.bypassRoutes)
    }

    @Test
    fun `LAN bypass changes the route plan independently of the policy config`() {
        val plans = listOf(false, true).map { bypass ->
            val config = SingboxPolicyTunConfig.parse(source, target, bypassLan = bypass)
            SingboxPolicyTunRunner.policyRoutePlan(config, listOf("203.0.113.17/32"), true, false)
        }
        assertEquals(false, plans[0].bypassLan)
        assertEquals(true, plans[1].bypassLan)
        assertTrue("0.0.0.0/1" in plans[0].tunnelRoutes)
        assertEquals(DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = true), plans[1].tunnelRoutes)
        assertEquals(plans[0].bypassRoutes, plans[1].bypassRoutes)
    }

    @Test
    fun `both policy backends reject only the reserved synthetic prefixes with and without LAN bypass`() {
        val adjacent = listOf("198.17.255.255/32", "198.20.0.0/32", "fbff:ffff::1/128", "fc00:4000::/128")
        for (linux in listOf(false, true)) {
            for (bypass in listOf(false, true)) {
                val config = SingboxPolicyTunConfig.parse(source, target, bypassLan = bypass)
                fun plan(routes: List<String>) = SingboxPolicyTunRunner.policyRoutePlan(config, routes, linux, false)
                assertEquals(adjacent, plan(adjacent).bypassRoutes)
                val fakeIpBoundaries = listOf(
                    "198.18.0.0/32",
                    "198.19.255.255/32",
                    "FC00::/128",
                    "fc00:3fff:ffff:ffff:ffff:ffff:ffff:ffff/128",
                )
                for (route in fakeIpBoundaries) {
                    val failure = assertThrows(IllegalArgumentException::class.java) { plan(adjacent + route) }
                    assertTrue(failure.message.orEmpty().contains("FakeIP"))
                }
            }
        }
    }
}
