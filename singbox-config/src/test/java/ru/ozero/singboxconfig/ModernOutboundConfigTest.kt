package ru.ozero.singboxconfig

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.AbstractBean
import ru.ozero.singboxfmt.AnyTlsBean
import ru.ozero.singboxfmt.Hysteria2Bean
import ru.ozero.singboxfmt.KryoSerializer
import ru.ozero.singboxfmt.ModernTlsBean
import ru.ozero.singboxfmt.TuicBean

class ModernOutboundConfigTest {
    @Test
    fun `hysteria port hopping and obfuscation survive generation`() {
        val bean = base(Hysteria2Bean()).apply {
            serverPorts = "443,1000-1002"
            hopInterval = "30s"
            upMbps = 10
            downMbps = 25
            obfs = "salamander"
            obfsPassword = "test-obfuscation"
            network = "udp"
            sni = "tls.example"
            alpn = "h3,h2"
        }
        val outbound = outbound(bean)
        assertEquals("hysteria2", outbound.getString("type"))
        val ports = outbound.getJSONArray("server_ports")
        assertEquals(listOf("443", "1000:1002"), (0 until ports.length()).map(ports::getString))
        assertFalse(outbound.has("server_port"))
        assertEquals("30s", outbound.getString("hop_interval"))
        assertEquals(10, outbound.getInt("up_mbps"))
        assertEquals(25, outbound.getInt("down_mbps"))
        assertEquals("udp", outbound.getString("network"))
        assertEquals("salamander", outbound.getJSONObject("obfs").getString("type"))
        assertEquals("test-obfuscation", outbound.getJSONObject("obfs").getString("password"))
        val tls = outbound.getJSONObject("tls")
        assertTrue(tls.getBoolean("enabled"))
        assertFalse(tls.has("insecure"))
        assertEquals("tls.example", tls.getString("server_name"))
        val alpn = tls.getJSONArray("alpn")
        assertEquals(listOf("h3", "h2"), (0 until alpn.length()).map(alpn::getString))
    }

    @Test
    fun `tuic optional fields and explicit relay mode survive generation`() {
        val bean = base(TuicBean()).apply {
            uuid = UUID
            congestionControl = "bbr"
            udpRelayMode = "native"
            heartbeat = "10s"
            network = "udp"
        }
        val configured = outbound(bean)
        assertEquals("tuic", configured.getString("type"))
        assertEquals(UUID, configured.getString("uuid"))
        assertEquals("bbr", configured.getString("congestion_control"))
        assertEquals("native", configured.getString("udp_relay_mode"))
        assertEquals("10s", configured.getString("heartbeat"))
        assertEquals("udp", configured.getString("network"))
        assertFalse(configured.has("udp_over_stream"))
        assertFalse(configured.has("zero_rtt_handshake"))

        bean.udpRelayMode = ""
        bean.udpOverStream = true
        bean.zeroRttHandshake = true
        val stream = outbound(bean)
        assertTrue(stream.getBoolean("udp_over_stream"))
        assertTrue(stream.getBoolean("zero_rtt_handshake"))
        assertFalse(stream.has("udp_relay_mode"))
    }

    @Test
    fun `anytls timing options survive generation and defaults remain omitted`() {
        val bean = base(AnyTlsBean()).apply {
            idleSessionCheckInterval = "20s"
            idleSessionTimeout = "1m"
            minIdleSession = 2
        }
        val configured = outbound(bean)
        assertEquals("anytls", configured.getString("type"))
        assertEquals("20s", configured.getString("idle_session_check_interval"))
        assertEquals("1m", configured.getString("idle_session_timeout"))
        assertEquals(2, configured.getInt("min_idle_session"))

        val defaults = outbound(base(AnyTlsBean()))
        assertEquals(443, defaults.getInt("server_port"))
        assertFalse(defaults.has("idle_session_check_interval"))
        assertFalse(defaults.has("idle_session_timeout"))
        assertFalse(defaults.has("min_idle_session"))
        assertFalse(defaults.getJSONObject("tls").has("server_name"))
        assertFalse(defaults.getJSONObject("tls").has("alpn"))
        assertTrue(defaults.getJSONObject("tls").getBoolean("enabled"))
    }

    @Test
    fun `modern profiles retain detours in a chain`() {
        val wrapper = base(Hysteria2Bean())
        val selected = base(TuicBean()).apply { uuid = UUID }
        val outbounds = JSONObject(ConfigBuilder.buildProfileChainConfig(selected, listOf(wrapper)))
            .getJSONArray("outbounds")
        assertEquals("hysteria2", outbounds.getJSONObject(0).getString("type"))
        assertFalse(outbounds.getJSONObject(0).has("detour"))
        assertEquals("tuic", outbounds.getJSONObject(1).getString("type"))
        assertEquals("chain-0", outbounds.getJSONObject(1).getString("detour"))
    }

    @Test
    fun `minimal hysteria and tuic omit optional settings`() {
        val hysteria = outbound(base(Hysteria2Bean()))
        assertEquals(443, hysteria.getInt("server_port"))
        listOf("server_ports", "hop_interval", "up_mbps", "down_mbps", "obfs", "network").forEach {
            assertFalse(hysteria.has(it), it)
        }
        val tuic = outbound(base(TuicBean()).apply { uuid = UUID })
        listOf(
            "congestion_control", "udp_relay_mode", "udp_over_stream", "zero_rtt_handshake", "heartbeat", "network",
        ).forEach { assertFalse(tuic.has(it), it) }
        assertEquals(443, tuic.getInt("server_port"))
        assertTrue(tuic.getJSONObject("tls").getBoolean("enabled"))
    }

    @Test
    fun `invalid modern settings are rejected before generating a config`() {
        val invalid = listOf(
            base(Hysteria2Bean()).apply { serverPorts = "1002-1000" },
            base(Hysteria2Bean()).apply { obfs = "salamander" },
            base(TuicBean()).apply {
                uuid = UUID
                udpRelayMode = "native"
                udpOverStream = true
            },
            base(AnyTlsBean()).apply { idleSessionTimeout = "invalid" },
        )
        invalid.forEach { bean ->
            assertEquals(
                BeanSupportDecision.Unsupported(BeanSupportError.UNSUPPORTED_CORE_FEATURE),
                ConfigBuilder.supportDecision(bean),
            )
            assertNull(ConfigBuilder.supportedCanonicalBean(bean))
            assertFailsWith<IllegalArgumentException> { ConfigBuilder.buildSingboxConfig(bean) }
        }
        assertTrue(ConfigBuilder.supportedCanonicalBean(base(AnyTlsBean())) != null)
    }

    @Test
    fun `modern blobs recover only under their own protocol`() {
        val profiles = listOf(
            PersistedProtocol.HYSTERIA2 to base(Hysteria2Bean()),
            PersistedProtocol.TUIC to base(TuicBean()).apply { uuid = UUID },
            PersistedProtocol.ANYTLS to base(AnyTlsBean()),
        )
        profiles.forEach { (protocol, bean) ->
            val bytes = KryoSerializer.serialize(bean)
            val success = assertIs<RecoveryResult.Success>(PersistedProfileRecovery.recover(bytes, protocol.id))
            assertEquals<Class<out AbstractBean>>(bean.javaClass, success.bean.javaClass)
            assertEquals(bean.serverAddress, success.bean.serverAddress)
            val mismatch = assertIs<RecoveryResult.Failure>(
                PersistedProfileRecovery.recover(bytes, PersistedProtocol.VLESS.id),
            )
            assertEquals(RecoveryFailureCategory.PROTOCOL_MISMATCH, mismatch.category)
        }
    }

    private fun outbound(bean: AbstractBean): JSONObject =
        JSONObject(ConfigBuilder.buildSingboxConfig(bean)).getJSONArray("outbounds").getJSONObject(0)

    private fun <T : ModernTlsBean> base(bean: T): T = bean.apply {
        serverAddress = "server.example"
        serverPort = 443
        password = "test-password"
    }

    private companion object {
        const val UUID = "12345678-1234-1234-1234-123456789abc"
    }
}
