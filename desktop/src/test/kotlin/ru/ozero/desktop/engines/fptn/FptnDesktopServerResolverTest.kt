package ru.ozero.desktop.engines.fptn

import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.routing.RouteConfigurationException
import ru.ozero.desktop.vpn.routing.UpstreamBypassResolver

class FptnDesktopServerResolverTest {
    @Test
    fun `selects numeric ipv4 endpoint for the ipv4-only native overlay`() {
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _ ->
                arrayOf(
                    InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 44)),
                    InetAddress.getByAddress(
                        byteArrayOf(
                            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                            0, 0, 0, 0, 0, 0, 0, 44,
                        )
                    ),
                )
            }),
        )

        assertEquals("192.0.2.44", resolver.resolveIpv4("fptn.example"))
    }

    @Test
    fun `fails closed when secure DNS has no ipv4 result`() {
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _ ->
                arrayOf(
                    InetAddress.getByAddress(
                        byteArrayOf(
                            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                            0, 0, 0, 0, 0, 0, 0, 44,
                        )
                    )
                )
            }),
        )

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolveIpv4("fptn.example")
        }
    }

    @Test
    fun `fails closed when secure DNS returns an empty answer`() {
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _: String -> emptyArray() }),
        )

        val failure = assertThrows(RouteConfigurationException::class.java) {
            resolver.resolveIpv4("fptn.example")
        }

        assertEquals("Could not resolve FPTN server to a secure IPv4 upstream address", failure.message)
    }

    @Test
    fun `numeric ipv4 server does not invoke hostname lookup`() {
        val resolver = FptnDesktopServerResolver(
            UpstreamBypassResolver(lookup = { _: String -> error("Numeric endpoint must not use DNS") }),
        )

        assertEquals("192.0.2.44", resolver.resolveIpv4("192.0.2.44"))
    }
}
