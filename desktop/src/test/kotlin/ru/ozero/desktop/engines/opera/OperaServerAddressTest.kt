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
        val config = OperaDesktopConfig.parse(
            org.json.JSONObject().put("serverAddress", address.toStoredValue()).toString(),
        )
        assertEquals(address.toStoredValue(), config.serverAddress)
    }

    @Test
    fun `structured fields enforce hostname ipv4 and port constraints`() {
        listOf(
            Triple("", "198.51.100.8", "443"),
            Triple("vpn.example", "", "443"),
            Triple("vpn.example", "198.51.100.8", " "),
            Triple("vpn.example", "198.51.100", "443"),
            Triple("vpn.example", "198.51.100.256", "443"),
            Triple("vpn.example", "198.51.100.x", "443"),
            Triple("vpn.example", "198.51.100.8", "0"),
            Triple("vpn.example", "198.51.100.8", "65536"),
            Triple("vpn.example", "198.51.100.8", "abc"),
        ).forEach { (host, ip, port) ->
            assertThrows(IllegalArgumentException::class.java) {
                OperaServerAddress.fromFields(host, ip, port)
            }
        }
    }

    @Test
    fun `parser accepts minimum and maximum IPv4 octets and port values`() {
        assertEquals(
            OperaServerAddress("vpn.example", "0.0.0.0", 1),
            OperaServerAddress.parse("vpn.example,0.0.0.0:1"),
        )
        assertEquals(
            OperaServerAddress("vpn.example", "255.255.255.255", 65_535),
            OperaServerAddress.parse("vpn.example,255.255.255.255:65535"),
        )
    }

    @Test
    fun `parser rejects malformed host and IPv4 syntax`() {
        listOf(
            "vpn example,198.51.100.8:443",
            ".example,198.51.100.8:443",
            "vpn..example,198.51.100.8:443",
            "vpn-.example,198.51.100.8:443",
            "-vpn.example,198.51.100.8:443",
            "vpn.example,198.051.100.8:443",
            "${"a".repeat(64)}.example,198.51.100.8:443",
            "${List(4) { "a".repeat(63) }.joinToString(".")},198.51.100.8:443",
            "vpn.example,198.51.100:443",
            "vpn.example,198.51.100..8:443",
            "vpn.example,198.51.100.256:443",
        ).forEach { value ->
            assertThrows(IllegalArgumentException::class.java) { OperaServerAddress.parse(value) }
        }
    }

    @Test
    fun `parser enforces stored address length limit`() {
        val tooLong = "a".repeat(OperaServerAddress.MAX_STORED_LENGTH + 1) + ",198.51.100.8:443"

        val failure = assertThrows(IllegalArgumentException::class.java) {
            OperaServerAddress.parse(tooLong)
        }

        assertEquals("Opera server address is too long", failure.message)
    }
}
