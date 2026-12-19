package ru.ozero.desktop.engines.warp

import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WarpRoutedSocksServerPublicAddressPolicyTest {
    @Test
    fun `public address policy blocks private reserved and non-unicast IPv4 ranges`() {
        val blocked = listOf(
            "0.0.0.0",
            "0.1.2.3",
            "10.20.30.40",
            "100.64.0.1",
            "127.0.0.1",
            "169.254.1.1",
            "172.16.0.1",
            "192.0.0.1",
            "192.0.2.1",
            "192.88.99.1",
            "192.168.1.1",
            "198.18.0.1",
            "198.51.100.1",
            "203.0.113.1",
            "224.0.0.1",
            "240.0.0.1",
        )

        blocked.forEach { address -> assertFalse(isPublicUnicast(address), address) }
        assertTrue(isPublicUnicast("8.8.8.8"))
    }

    @Test
    fun `public address policy accepts global IPv6 and rejects local special multicast and other ranges`() {
        assertTrue(isPublicUnicast("2001:4860:4860::8888"))
        assertFalse(isPublicUnicast("1fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"))
        assertTrue(isPublicUnicast("2000::"))
        assertTrue(isPublicUnicast("3fff:ffff:ffff:ffff:ffff:ffff:ffff:ffff"))
        assertFalse(isPublicUnicast("4000::1"))
        assertFalse(isPublicUnicast("fd00::1"))
        assertFalse(isPublicUnicast("fe80::1"))
        assertFalse(isPublicUnicast("::1"))
        assertFalse(isPublicUnicast("::"))
        assertFalse(isPublicUnicast("ff02::1"))
    }

    private fun isPublicUnicast(address: String): Boolean {
        val method = WarpRoutedSocksServer.Companion::class.java.getDeclaredMethod(
            "isPublicUnicast",
            InetAddress::class.java,
        ).apply { isAccessible = true }
        return method.invoke(WarpRoutedSocksServer.Companion, InetAddress.getByName(address)) as Boolean
    }
}
