package ru.ozero.desktop.engines.fptn

import java.io.IOException
import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver

class FptnDesktopServerResolverMatrixTest {
    @Test
    fun `resolver selects the lowest numeric IPv4 route when lookup mixes address families`() {
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _ ->
                arrayOf(
                    address(192, 0, 2, 44),
                    InetAddress.getByName("2001:db8::1"),
                    address(192, 0, 2, 3),
                )
            }),
        )

        assertEquals("192.0.2.3", resolver.resolveIpv4("vpn.example"))
    }

    @Test
    fun `hostname normalization is applied before the injected secure lookup`() {
        val lookups = mutableListOf<String>()
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { host ->
                lookups += host
                arrayOf(address(198, 51, 100, 8))
            }),
        )

        assertEquals("198.51.100.8", resolver.resolveIpv4("VPN.Example."))
        assertEquals(listOf("vpn.example."), lookups)
    }

    @Test
    fun `IPv6 numeric literals never invoke lookup and cannot satisfy IPv4-only result`() {
        var lookups = 0
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _ ->
                lookups++
                error("Numeric addresses must bypass hostname lookup")
            }),
        )

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolveIpv4("2001:db8::8")
        }
        assertEquals(0, lookups)
    }

    @Test
    fun `IPv6-only hostname cannot start the IPv4 native client`() {
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _ -> arrayOf(InetAddress.getByName("2001:db8::8")) }),
        )

        assertThrows(RouteConfigurationException::class.java) { resolver.resolveIpv4("vpn.example") }
    }

    @Test
    fun `malformed host and URL endpoint forms fail before DNS lookup`() {
        var lookups = 0
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _ ->
                lookups++
                arrayOf(address(192, 0, 2, 8))
            }),
        )

        listOf("", " ", "vpn.example:443", "https://vpn.example", "a..example", "999.1.1.1")
            .forEach { host ->
                assertThrows(IllegalArgumentException::class.java) { resolver.resolveIpv4(host) }
            }

        assertEquals(0, lookups)
    }

    @Test
    fun `secure DNS failure remains a route configuration failure with its cause`() {
        val dnsFailure = IOException("upstream lookup failed")
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _: String -> throw dnsFailure }),
        )

        val failure = assertThrows(RouteConfigurationException::class.java) {
            resolver.resolveIpv4("vpn.example")
        }

        assertTrue(failure.message.orEmpty().contains("resolve"))
        assertEquals(dnsFailure, failure.cause?.cause)
    }

    private fun address(vararg octets: Int): InetAddress =
        InetAddress.getByAddress(octets.map { it.toByte() }.toByteArray())
}
