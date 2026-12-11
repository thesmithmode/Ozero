package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LinuxRouteConfiguratorValidationMatrixTest {
    @Test
    fun `all privileged lease entry points reject non-Linux systems before starting the helper`() =
        withOsName("Windows 11") {
            val configurator = LinuxRouteConfigurator()

            assertThrows(IllegalArgumentException::class.java) {
                configurator.activate(routePlan())
            }
            assertThrows(IllegalArgumentException::class.java) {
                configurator.createSingboxPolicyTunLease(
                    RoutePlan.SINGBOX_TUN_ADDRESSES,
                    RoutePlan.SINGBOX_TUN_MTU,
                )
            }
            assertThrows(IllegalArgumentException::class.java) {
                configurator.createUrnetworkTunLease(listOf("10.88.0.2/32"), 1500)
            }
            assertThrows(IllegalArgumentException::class.java) {
                configurator.createFptnTunLease()
            }
        }

    @Test
    fun `sing-box lease rejects unsupported address ordering and MTU`() = withOsName("Linux") {
        val configurator = LinuxRouteConfigurator()

        assertThrows(IllegalArgumentException::class.java) {
            configurator.createSingboxPolicyTunLease(emptyList(), RoutePlan.SINGBOX_TUN_MTU)
        }
        assertThrows(IllegalArgumentException::class.java) {
            configurator.createSingboxPolicyTunLease(
                RoutePlan.SINGBOX_TUN_ADDRESSES.reversed(),
                RoutePlan.SINGBOX_TUN_MTU,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            configurator.createSingboxPolicyTunLease(
                RoutePlan.SINGBOX_TUN_ADDRESSES,
                RoutePlan.SINGBOX_TUN_MTU + 1,
            )
        }
    }

    @Test
    fun `URnetwork helper bounds address counts and tunnel MTU before broker access`() = withOsName("Linux") {
        val configurator = LinuxRouteConfigurator()

        listOf(
            emptyList(),
            List(17) { "10.88.0.2/32" },
        ).forEach { addresses ->
            assertThrows(IllegalArgumentException::class.java) {
                configurator.createUrnetworkTunLease(addresses, 1500)
            }
        }
        listOf(575, 9001).forEach { mtu ->
            assertThrows(IllegalArgumentException::class.java) {
                configurator.createUrnetworkTunLease(listOf("10.88.0.2/32"), mtu)
            }
        }
    }

    @Test
    fun `route activation rejects invalid interface and missing Linux fwmark before helper access`() =
        withOsName("Linux") {
            val base = routePlan()

            assertThrows(IllegalArgumentException::class.java) {
                LinuxRouteConfigurator().activate(base.copy(interfaceName = "interface-name-too-long"))
            }
            assertThrows(IllegalArgumentException::class.java) {
                LinuxRouteConfigurator().activate(base.copy(fwmark = null))
            }
        }

    private fun routePlan() = RoutePlan(
        interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
        tunnelRoutes = listOf("0.0.0.0/1"),
        bypassRoutes = listOf("198.51.100.10/32"),
    )

    private fun withOsName(osName: String, action: () -> Unit) {
        val originalOsName = System.getProperty("os.name")
        try {
            System.setProperty("os.name", osName)
            action()
        } finally {
            if (originalOsName == null) {
                System.clearProperty("os.name")
            } else {
                System.setProperty("os.name", originalOsName)
            }
        }
    }
}
