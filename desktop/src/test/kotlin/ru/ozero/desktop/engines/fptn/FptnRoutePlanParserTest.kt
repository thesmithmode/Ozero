package ru.ozero.desktop.engines.fptn

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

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

    private fun readyEvent(dns: List<String>): JSONObject = JSONObject()
        .put("interfaceName", "ozero-fptn")
        .put("addresses", JSONArray(listOf("10.7.0.2/32", "fd00::2/128")))
        .put("mtu", 1420)
        .put("tunnelRoutes", JSONArray(listOf("0.0.0.0/1", "128.0.0.0/1")))
        .put("bypassRoutes", JSONArray(listOf("203.0.113.2/32")))
        .put("dnsServers", JSONArray(dns))
}
