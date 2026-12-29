package ru.ozero.desktop.engines.warp

import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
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

    @Test
    fun `default server rejects a reachable loopback target`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { target ->
            WarpRoutedSocksServer(routeActive = { true }).use { server ->
                val endpoint = server.start()
                val factory = WarpSocksSocketFactory(endpoint.port, endpoint.username, endpoint.password)
                factory.createSocket().use { client ->
                    val failure = assertThrows(ConnectException::class.java) {
                        client.connect(InetSocketAddress("127.0.0.1", target.localPort), 2_000)
                    }
                    assertEquals("WARP SOCKS connect failed with status 4", failure.message)
                }
            }
        }
    }

    private fun isPublicUnicast(address: String): Boolean =
        WarpPublicAddressPolicy.isPublicUnicast(InetAddress.getByName(address))
}
