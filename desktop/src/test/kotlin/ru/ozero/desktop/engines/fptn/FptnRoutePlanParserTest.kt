package ru.ozero.desktop.engines.fptn

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RoutePlan

class FptnRoutePlanParserTest {
    private val connection = FptnDesktopConnection()

    @Test
    fun `Linux route plan uses DNS addresses negotiated with FPTN`() {
        val plan = connection.parseRoutePlan(readyEvent(dns = listOf("100.64.0.1", "fd00::53")), windows = false)

        assertEquals(listOf("100.64.0.1", "fd00::53"), plan.dnsServers)
        assertEquals("ozero-fptn", plan.interfaceName)
        assertEquals(true, plan.externalTunnel)
    }

    @Test
    fun `Linux route plan rejects incomplete DNS returned by FPTN`() {
        assertThrows(IllegalArgumentException::class.java) {
            connection.parseRoutePlan(readyEvent(dns = listOf("100.64.0.1")), windows = false)
        }
    }

    @Test
    fun `Linux route plan rejects non numeric FPTN DNS values`() {
        assertThrows(IllegalArgumentException::class.java) {
            connection.parseRoutePlan(readyEvent(dns = listOf("resolver.example", "fd00::53")), windows = false)
        }
    }

    @Test
    fun `Windows route plan keeps the negotiated routes without Linux marks or external tunnel ownership`() {
        val plan = connection.parseRoutePlan(
            readyEvent(dns = listOf("100.64.0.1", "fd00::53")),
            windows = true,
        )

        assertNull(plan.fwmark)
        assertFalse(plan.externalTunnel)
        assertFalse(plan.bypassLan)
        assertEquals(listOf("0.0.0.0/1", "128.0.0.0/1"), plan.tunnelRoutes)
    }

    @Test
    fun `LAN bypass selects IPv4-only or dual-stack public route sets from negotiated families`() {
        val ipv4Only = connection.parseRoutePlan(
            readyEvent(
                dns = listOf("100.64.0.1", "100.64.0.2"),
                tunnelRoutes = listOf("0.0.0.0/0"),
            ),
            windows = false,
            bypassLan = true,
        )
        val dualStack = connection.parseRoutePlan(
            readyEvent(
                dns = listOf("100.64.0.1", "fd00::53"),
                tunnelRoutes = listOf("0.0.0.0/0", "::/0"),
            ),
            windows = false,
            bypassLan = true,
        )

        assertTrue(ipv4Only.bypassLan)
        assertFalse(ipv4Only.tunnelRoutes.contains("2000::/3"))
        assertTrue(dualStack.tunnelRoutes.contains("2000::/3"))
        assertTrue(dualStack.externalTunnel)
        assertEquals(RoutePlan.MARKED_PROXY_FWMARK, dualStack.fwmark)
    }

    @Test
    fun `Windows LAN bypass keeps platform ownership and negotiated address families`() {
        val plan = connection.parseRoutePlan(
            readyEvent(
                dns = listOf("100.64.0.1", "fd00::53"),
                tunnelRoutes = listOf("0.0.0.0/0", "::/0"),
            ),
            windows = true,
            bypassLan = true,
        )

        assertTrue(plan.bypassLan)
        assertFalse(plan.externalTunnel)
        assertNull(plan.fwmark)
        assertTrue(plan.tunnelRoutes.contains("2000::/3"))
    }

    @Test
    fun `route plan parser drops blank array values before constructing the plan`() {
        val event = readyEvent(dns = listOf("100.64.0.1", "fd00::53"))
            .put("addresses", JSONArray(listOf("10.7.0.2/32", "", "  ")))
            .put("bypassRoutes", JSONArray(listOf("203.0.113.2/32", "")))

        val plan = connection.parseRoutePlan(event, windows = false)

        assertEquals(listOf("10.7.0.2/32"), plan.addresses)
        assertEquals(listOf("203.0.113.2/32"), plan.bypassRoutes)
    }

    private fun readyEvent(
        dns: List<String>,
        tunnelRoutes: List<String> = listOf("0.0.0.0/1", "128.0.0.0/1"),
    ): JSONObject = JSONObject()
        .put("interfaceName", "ozero-fptn")
        .put("addresses", JSONArray(listOf("10.7.0.2/32", "fd00::2/128")))
        .put("mtu", 1420)
        .put("tunnelRoutes", JSONArray(tunnelRoutes))
        .put("bypassRoutes", JSONArray(listOf("203.0.113.2/32")))
        .put("dnsServers", JSONArray(dns))
}
