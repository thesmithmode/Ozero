package ru.ozero.desktop.engines.opera

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class OperaServerAddressTest {
    @Test
    fun `structured fields roundtrip through the stored endpoint format`() {
        val address = OperaServerAddress.fromFields(" vpn.example ", " 198.51.100.8 ", " 443 ")

        assertEquals(OperaServerAddress("vpn.example", "198.51.100.8", 443), address)
        assertEquals("vpn.example,198.51.100.8:443", address.toStoredValue())
        assertEquals(address, OperaServerAddress.parse(address.toStoredValue()))
        assertEquals(address.toStoredValue(), OperaDesktopConfig.parse(
            org.json.JSONObject().put("serverAddress", address.toStoredValue()).toString(),
        ).serverAddress)
    }

    @Test
    fun `structured fields enforce hostname ipv4 and port constraints`() {
        listOf(
            Triple("", "198.51.100.8", "443"),
            Triple("vpn.example", "198.51.100", "443"),
            Triple("vpn.example", "198.51.100.256", "443"),
            Triple("vpn.example", "198.51.100.8", "0"),
            Triple("vpn.example", "198.51.100.8", "65536"),
            Triple("vpn.example", "198.51.100.8", "abc"),
        ).forEach { (host, ip, port) ->
            assertThrows(IllegalArgumentException::class.java) {
                OperaServerAddress.fromFields(host, ip, port)
            }
        }
    }
}
