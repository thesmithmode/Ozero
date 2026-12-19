package ru.ozero.desktop.engines.singbox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import ru.ozero.desktop.vpn.forwarder.SocksEndpoint

class DesktopProxyEndpointPresentationTest {
    @Test
    fun `only local proxy targets expose an endpoint`() {
        assertEquals("127.0.0.1:23456", SocksEndpoint("127.0.0.1", 23456).displayAddress())
        assertEquals("[::1]:23456", SocksEndpoint("::1", 23456).displayAddress())
        assertEquals(
            SocksEndpoint("127.0.0.1", 23456),
            localProxyEndpointFor(Target(host = "localhost", port = 23456)),
        )
        assertEquals(
            SocksEndpoint("::1", 23456),
            localProxyEndpointFor(Target(host = "0:0:0:0:0:0:0:1", port = 23456)),
        )

        assertNull(localProxyEndpointFor(null))
        assertNull(localProxyEndpointFor(Target(host = "127.0.0.1", port = null)))
        for (host in listOf("2001:db8::1", "::ffff:127.0.0.1", ":::")) {
            assertNull(localProxyEndpointFor(Target(host, 23456)), host)
        }
        assertNull(localProxyEndpointFor(Target(host = "203.0.113.8", port = 23456)))
        assertNull(localProxyEndpointFor(Target(host = null, port = 23456)))
        assertNull(localProxyEndpointFor(Target(host = "127.0.0.1", port = 0)))
        assertNull(localProxyEndpointFor(Target(host = "127.0.0.1", port = 23456, bridge = true)))
    }

    private class Target(
        override val host: String?,
        override val port: Int?,
        private val bridge: Boolean = false,
    ) : PolicyTunTarget {
        override val engineId: String = "test"
        override val upstreamHosts: List<String> = listOf("upstream.example")
        override val isBridge: Boolean = bridge
        override val interfaceName: String? = null
        override val parentHelperLeaseId: String? = null
        override val startsAfterProtectedRoutes: Boolean = false
        override fun startAfterProtectedRoutes(bypassRoutes: Collection<String>) = Unit
        override fun exitSignal() = null
        override fun isExited() = false
        override fun outboundJson() = org.json.JSONObject()
        override fun close() = Unit
    }
}
