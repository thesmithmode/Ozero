package ru.ozero.desktop.vpn.forwarder

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HevSocksTunnelConfigBoundaryTest {
    @Test
    fun `accepts tunnel interface and numeric setting boundaries`() {
        val lowerBounds = config(
            interfaceName = "OZERO123456789",
            mtu = 576,
            ipv4Address = "0.0.0.0",
            ipv6Address = null,
            wintunRingCapacityBytes = 131_072,
            startupGraceMillis = 0,
        )
        val upperBounds = config(
            interfaceName = "ozero123456789",
            mtu = 9000,
            ipv4Address = "255.255.255.255",
            ipv6Address = "2001:db8::1",
            wintunRingCapacityBytes = 67_108_864,
            startupGraceMillis = 5000,
        )

        assertEquals(576, lowerBounds.mtu)
        assertEquals(0, lowerBounds.startupGraceMillis)
        assertEquals(9000, upperBounds.mtu)
        assertEquals(5000, upperBounds.startupGraceMillis)
        assertEquals(67_108_864, upperBounds.wintunRingCapacityBytes)
    }

    @Test
    fun `rejects invalid interface and numeric setting boundaries`() {
        val invalidConfigurations = listOf(
            "interface name must use reserved prefix" to { config(interfaceName = "tun0") },
            "interface name must use safe characters" to { config(interfaceName = "ozero/tun") },
            "interface name must fit the limit" to { config(interfaceName = "ozero123456789x") },
            "MTU below minimum" to { config(mtu = 575) },
            "MTU above maximum" to { config(mtu = 9001) },
            "IPv4 octet above maximum" to { config(ipv4Address = "256.0.0.1") },
            "IPv4 leading zero" to { config(ipv4Address = "01.2.3.4") },
            "IPv4 hostname" to { config(ipv4Address = "server.example") },
            "IPv4 missing octet" to { config(ipv4Address = "192.0.2") },
            "IPv4 empty octet" to { config(ipv4Address = "127..0.1") },
            "IPv4 signed octet" to { config(ipv4Address = "127.0.-1.1") },
            "IPv4 mapped IPv6" to { config(ipv6Address = "::ffff:192.0.2.10") },
            "IPv6 zone identifier" to { config(ipv6Address = "fe80::1%1") },
            "IPv6 too long" to { config(ipv6Address = "1:".repeat(23)) },
            "IPv6 multiple compression" to { config(ipv6Address = "2001::1::2") },
            "IPv6 hostname" to { config(ipv6Address = "server.example") },
            "IPv6 non-hex characters" to { config(ipv6Address = "2001::zz") },
            "Wintun ring below minimum" to { config(wintunRingCapacityBytes = 131_071) },
            "Wintun ring above maximum" to { config(wintunRingCapacityBytes = 67_108_865) },
            "Wintun ring must be a power of two" to { config(wintunRingCapacityBytes = 131_073) },
            "startup grace below minimum" to { config(startupGraceMillis = -1) },
            "startup grace above maximum" to { config(startupGraceMillis = 5001) },
        )

        invalidConfigurations.forEach { (description, createConfig) ->
            assertThrows(IllegalArgumentException::class.java, { createConfig() }, description)
        }
    }

    private fun config(
        interfaceName: String = "ozero",
        mtu: Int = 1500,
        ipv4Address: String = "198.18.0.1",
        ipv6Address: String? = "fc00::1",
        wintunRingCapacityBytes: Long = 4_194_304,
        startupGraceMillis: Long = 250,
    ) = HevSocksTunnelConfig(
        interfaceName = interfaceName,
        mtu = mtu,
        ipv4Address = ipv4Address,
        ipv6Address = ipv6Address,
        wintunRingCapacityBytes = wintunRingCapacityBytes,
        startupGraceMillis = startupGraceMillis,
    )
}
