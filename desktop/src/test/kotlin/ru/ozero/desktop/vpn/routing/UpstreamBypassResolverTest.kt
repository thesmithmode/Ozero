package ru.ozero.desktop.vpn.routing

import java.net.InetAddress
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class UpstreamBypassResolverTest {
    @Test
    fun `resolves normalized hostnames into exact ipv4 and ipv6 bypass routes`() {
        val lookedUp = mutableListOf<String>()
        val resolver = UpstreamBypassResolver { hostname ->
            lookedUp += hostname
            arrayOf(
                InetAddress.getByAddress(byteArrayOf(192.toByte(), 0, 2, 19)),
                InetAddress.getByAddress(byteArrayOf(
                    0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
                    0, 0, 0, 0, 0, 0, 0, 19,
                )),
            )
        }

        val routes = resolver.resolve(listOf("Proxy.Example."))

        assertEquals(listOf("proxy.example."), lookedUp)
        assertEquals(listOf("192.0.2.19/32", "2001:db8::13/128"), routes)
    }

    @Test
    fun `numeric upstream addresses do not invoke hostname lookup`() {
        val resolver = UpstreamBypassResolver {
            throw AssertionError("Numeric upstream addresses must not use DNS")
        }

        val routes = resolver.resolve(listOf("192.0.2.19", "2001:db8::13"))

        assertEquals(listOf("192.0.2.19/32", "2001:db8::13/128"), routes)
    }

    @Test
    fun `failed secure resolution does not fall back to another resolver`() {
        val resolver = UpstreamBypassResolver { throw IllegalStateException("DoH unavailable") }

        assertThrows(RouteConfigurationException::class.java) {
            resolver.resolve(listOf("proxy.example"))
        }
    }
}
