package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxBridgeRouteTablePlanTest {
    private fun plan(
        interfaceName: String = RoutePlan.SINGBOX_LINUX_INTERFACE,
        externalTunnel: Boolean = true,
        bridgeRouteTables: List<Int> = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
    ) = RoutePlan(
        interfaceName = interfaceName,
        addresses = listOf("10.89.0.1/30", "fd89::1/126"),
        mtu = RoutePlan.SINGBOX_TUN_MTU,
        fwmark = RoutePlan.MARKED_PROXY_FWMARK,
        tunnelRoutes = listOf("0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"),
        bypassRoutes = emptyList(),
        externalTunnel = externalTunnel,
        bridgeRouteTables = bridgeRouteTables,
    )

    @Test
    fun `bridge route table plan only accepts its reserved singbox lease`() {
        plan()
        plan(bridgeRouteTables = listOf(20300, 20301, 20302))

        assertThrows(IllegalArgumentException::class.java) {
            plan(bridgeRouteTables = listOf(20300, 20302))
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan(bridgeRouteTables = listOf(20300, 20301, 20302, 20303))
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan(bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE + 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan(interfaceName = "eth0")
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan(externalTunnel = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            plan(
                bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE) +
                    listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
            )
        }
    }
}
