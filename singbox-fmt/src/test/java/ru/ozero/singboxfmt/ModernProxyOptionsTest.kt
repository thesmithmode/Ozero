package ru.ozero.singboxfmt

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ModernProxyOptionsTest {
    private fun <T : ModernTlsBean> T.ready(): T = apply {
        serverAddress = "example.org"
        serverPort = 443
        password = "secret"
    }

    @Test
    fun `modern protocol labels identify the saved profile types`() {
        assertEquals("HYSTERIA2", Hysteria2Bean().protocolLabel())
        assertEquals("TUIC", TuicBean().protocolLabel())
        assertEquals("ANYTLS", AnyTlsBean().protocolLabel())
    }

    @Test
    fun `transport aliases use canonical sing-box names`() {
        assertEquals("tcp", normalizeSingboxTransport(""))
        assertEquals("tcp", normalizeSingboxTransport(" RAW "))
        assertEquals("ws", normalizeSingboxTransport("WebSocket"))
        assertEquals("http", normalizeSingboxTransport("H2"))
        assertEquals("splithttp", normalizeSingboxTransport("xhttp"))
        assertEquals("grpc", normalizeSingboxTransport("grpc"))
    }

    @Test
    fun `modern credentials require a password and tuic also requires a uuid`() {
        val hy = Hysteria2Bean()
        val any = AnyTlsBean()
        val tuic = TuicBean()
        for (bean in listOf(hy, any, tuic)) assertFalse(bean.hasRequiredOutboundCredentials())
        hy.password = "password"
        any.password = "password"
        tuic.password = "password"
        assertTrue(hy.hasRequiredOutboundCredentials())
        assertTrue(any.hasRequiredOutboundCredentials())
        assertFalse(tuic.hasRequiredOutboundCredentials())
        tuic.uuid = "identity"
        assertTrue(tuic.hasRequiredOutboundCredentials())
        tuic.password = " "
        assertFalse(tuic.hasRequiredOutboundCredentials())
    }

    @Test
    fun `common server and alpn options must be valid`() {
        val bean = AnyTlsBean().ready()
        assertTrue(bean.hasSupportedModernOptions())
        bean.serverAddress = " "
        assertFalse(bean.hasSupportedModernOptions())
        bean.serverAddress = "example.org"
        bean.serverPort = 0
        assertFalse(bean.hasSupportedModernOptions())
        bean.serverPort = 65536
        assertFalse(bean.hasSupportedModernOptions())
        bean.serverPort = 443
        bean.password = ""
        assertFalse(bean.hasSupportedModernOptions())
        bean.password = "secret"
        for (invalid in listOf("h2,", "h2, http/1.1", ",h2")) {
            bean.alpn = invalid
            assertFalse(bean.hasSupportedModernOptions(), invalid)
        }
        bean.alpn = "h2,http/1.1"
        assertTrue(bean.hasSupportedModernOptions())
    }

    @Test
    fun `hysteria port ranges and transport options are validated`() {
        val bean = Hysteria2Bean().ready()
        for (ports in listOf("", "1", "443,1000-2000", "1:65535")) {
            bean.serverPorts = ports
            assertTrue(bean.hasSupportedModernOptions(), ports)
        }
        for (ports in listOf("0", "65536", "abc", "1-2-3", "2-1", "443,")) {
            bean.serverPorts = ports
            assertFalse(bean.hasSupportedModernOptions(), ports)
        }
        bean.serverPorts = ""
        bean.hopInterval = "1h30m"
        bean.upMbps = 1
        bean.downMbps = 1
        bean.network = "udp"
        bean.obfs = "salamander"
        bean.obfsPassword = "secret"
        assertTrue(bean.hasSupportedModernOptions())
        bean.hopInterval = "tomorrow"
        assertFalse(bean.hasSupportedModernOptions())
        bean.hopInterval = ""
        bean.upMbps = -1
        assertFalse(bean.hasSupportedModernOptions())
        bean.upMbps = 0
        bean.downMbps = -1
        assertFalse(bean.hasSupportedModernOptions())
        bean.downMbps = 0
        bean.network = "icmp"
        assertFalse(bean.hasSupportedModernOptions())
        bean.network = "tcp"
        bean.obfsPassword = ""
        assertFalse(bean.hasSupportedModernOptions())
        bean.obfs = ""
        bean.obfsPassword = "secret"
        assertFalse(bean.hasSupportedModernOptions())
        bean.obfs = "other"
        assertFalse(bean.hasSupportedModernOptions())
    }

    @Test
    fun `tuic validates identity congestion relay and heartbeat`() {
        val bean = TuicBean().ready()
        assertFalse(bean.hasSupportedModernOptions())
        bean.uuid = "12345678-1234-1234-1234-123456789abc"
        for (control in listOf("", "cubic", "new_reno", "bbr")) {
            bean.congestionControl = control
            assertTrue(bean.hasSupportedModernOptions(), control)
        }
        bean.congestionControl = "invalid"
        assertFalse(bean.hasSupportedModernOptions())
        bean.congestionControl = ""
        for (mode in listOf("", "native", "quic")) {
            bean.udpRelayMode = mode
            assertTrue(bean.hasSupportedModernOptions(), mode)
        }
        bean.udpRelayMode = "invalid"
        assertFalse(bean.hasSupportedModernOptions())
        bean.udpRelayMode = "native"
        bean.udpOverStream = true
        assertFalse(bean.hasSupportedModernOptions())
        bean.udpRelayMode = ""
        assertTrue(bean.hasSupportedModernOptions())
        bean.heartbeat = "2s"
        bean.network = "tcp"
        assertTrue(bean.hasSupportedModernOptions())
        bean.heartbeat = "-1s"
        assertFalse(bean.hasSupportedModernOptions())
        bean.heartbeat = ""
        bean.network = "invalid"
        assertFalse(bean.hasSupportedModernOptions())
    }

    @Test
    fun `anytls validates idle durations and session count`() {
        val bean = AnyTlsBean().ready()
        bean.idleSessionCheckInterval = "1.5s"
        bean.idleSessionTimeout = "1m"
        bean.minIdleSession = 1
        assertTrue(bean.hasSupportedModernOptions())
        bean.idleSessionCheckInterval = "bad"
        assertFalse(bean.hasSupportedModernOptions())
        bean.idleSessionCheckInterval = ""
        bean.idleSessionTimeout = "bad"
        assertFalse(bean.hasSupportedModernOptions())
        bean.idleSessionTimeout = ""
        bean.minIdleSession = -1
        assertFalse(bean.hasSupportedModernOptions())
    }
}
