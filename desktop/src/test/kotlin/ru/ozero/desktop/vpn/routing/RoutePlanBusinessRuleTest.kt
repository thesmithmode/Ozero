package ru.ozero.desktop.vpn.routing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class RoutePlanBusinessRuleTest {
    @Test
    fun `accepts supported full egress only external and bridge route lease plans`() {
        val fullTunnel = plan()
        val egressOnly = plan(
            interfaceName = "ozero-urnet",
            tunnelRoutes = emptyList(),
            egressOnly = true,
        )
        val externalDns = plan(
            interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
            externalTunnel = true,
            dnsServers = listOf("1.1.1.1", "8.8.8.8"),
        )
        val bridgeLease = plan(
            interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
            externalTunnel = true,
            bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
        )
        val publicRouteSet = DesktopLanRoutePolicy.tunnelRoutes(includeIpv6 = false)
        val lanBypass = plan(tunnelRoutes = publicRouteSet, bypassLan = true)
        val markedProxy = plan(bypassRoutes = emptyList())

        assertEquals(listOf("0.0.0.0/0"), fullTunnel.tunnelRoutes)
        assertEquals(emptyList<String>(), egressOnly.tunnelRoutes)
        assertEquals(true, egressOnly.egressOnly)
        assertEquals(2, externalDns.dnsServers.size)
        assertEquals(listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE), bridgeLease.bridgeRouteTables)
        assertEquals(publicRouteSet, lanBypass.tunnelRoutes)
        assertEquals(true, lanBypass.bypassLan)
        assertEquals(RoutePlan.MARKED_PROXY_FWMARK, markedProxy.fwmark)

        listOf("ozero-fptn", "ozero-urnet", RoutePlan.SINGBOX_LINUX_INTERFACE).forEach { interfaceName ->
            assertEquals(interfaceName, plan(interfaceName = interfaceName, externalTunnel = true).interfaceName)
        }
    }

    @Test
    fun `egress only plans cannot claim system tunnel policy or omit endpoint bypass`() {
        val invalidPlans = listOf(
            "system tunnel routes" to { plan(egressOnly = true) },
            "LAN policy" to {
                plan(egressOnly = true, tunnelRoutes = emptyList(), bypassLan = true)
            },
            "DNS configuration" to {
                plan(egressOnly = true, tunnelRoutes = emptyList(), dnsServers = listOf("1.1.1.1"))
            },
            "endpoint bypass" to {
                plan(egressOnly = true, tunnelRoutes = emptyList(), bypassRoutes = emptyList())
            },
            "bridge table ownership" to {
                plan(
                    interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
                    externalTunnel = true,
                    tunnelRoutes = emptyList(),
                    egressOnly = true,
                    bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
                )
            },
        )

        invalidPlans.forEach { (description, createPlan) ->
            assertThrows(IllegalArgumentException::class.java, { createPlan() }, description)
        }
    }

    @Test
    fun `enforces helper ownership DNS endpoint and bounded route metadata`() {
        val invalidPlans = listOf(
            "external tunnel interface" to { plan(interfaceName = "tun0", externalTunnel = true) },
            "bridge table must be reserved" to {
                plan(
                    interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
                    externalTunnel = true,
                    bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE + 1),
                )
            },
            "bridge table needs external tunnel ownership" to {
                plan(
                    interfaceName = RoutePlan.SINGBOX_LINUX_INTERFACE,
                    bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
                )
            },
            "bridge table needs the sing-box interface" to {
                plan(
                    interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                    externalTunnel = true,
                    bridgeRouteTables = listOf(RoutePlan.SINGBOX_BRIDGE_TABLE_INDEX_BASE),
                )
            },
            "DNS is reserved for external tunnel plans" to { plan(dnsServers = listOf("1.1.1.1")) },
            "DNS server count" to {
                plan(
                    interfaceName = RoutePlan.FPTN_WINDOWS_INTERFACE,
                    externalTunnel = true,
                    dnsServers = List(RoutePlan.MAX_DNS_SERVERS + 1) { "1.1.1.1" },
                )
            },
            "fwmark must be positive" to { plan(fwmark = 0) },
            "unmarked plans need an endpoint bypass" to { plan(fwmark = null, bypassRoutes = emptyList()) },
            "bypass routes must be endpoint host routes" to { plan(bypassRoutes = listOf("1.1.1.0/24")) },
            "invalid bypass LAN route set" to { plan(bypassLan = true) },
            "tunnel address count" to {
                plan(addresses = List(RoutePlan.MAX_PLAN_ENTRIES + 1) { "198.18.0.1/32" })
            },
            "tunnel route count" to {
                plan(tunnelRoutes = List(RoutePlan.MAX_PLAN_ENTRIES + 1) { "0.0.0.0/0" })
            },
            "bypass route count" to {
                plan(bypassRoutes = List(RoutePlan.MAX_PLAN_ENTRIES + 1) { "1.1.1.1/32" })
            },
            "permitted egress name" to { plan(permittedEgressInterfaces = listOf("tun0")) },
            "permitted egress names must be unique" to {
                plan(permittedEgressInterfaces = listOf("ozero0", "ozero0"))
            },
            "permitted egress interface count" to {
                plan(permittedEgressInterfaces = List(17) { "ozero$it" })
            },
            "route plan version" to { plan(version = RoutePlan.CURRENT_VERSION + 1) },
        )

        invalidPlans.forEach { (description, createPlan) ->
            assertThrows(IllegalArgumentException::class.java, { createPlan() }, description)
        }
    }

    private fun plan(
        interfaceName: String = "ozero-test",
        addresses: List<String> = emptyList(),
        fwmark: Int? = RoutePlan.MARKED_PROXY_FWMARK,
        tunnelRoutes: List<String> = listOf("0.0.0.0/0"),
        bypassRoutes: List<String> = listOf("1.1.1.1/32"),
        bypassLan: Boolean = false,
        version: Int = RoutePlan.CURRENT_VERSION,
        externalTunnel: Boolean = false,
        dnsServers: List<String> = emptyList(),
        egressOnly: Boolean = false,
        permittedEgressInterfaces: List<String> = emptyList(),
        bridgeRouteTables: List<Int> = emptyList(),
    ) = RoutePlan(
        interfaceName = interfaceName,
        addresses = addresses,
        fwmark = fwmark,
        tunnelRoutes = tunnelRoutes,
        bypassRoutes = bypassRoutes,
        bypassLan = bypassLan,
        version = version,
        externalTunnel = externalTunnel,
        dnsServers = dnsServers,
        egressOnly = egressOnly,
        permittedEgressInterfaces = permittedEgressInterfaces,
        bridgeRouteTables = bridgeRouteTables,
    )
}
