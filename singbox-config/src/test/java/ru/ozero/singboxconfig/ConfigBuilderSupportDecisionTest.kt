package ru.ozero.singboxconfig

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import ru.ozero.singboxfmt.VMessBean
import ru.ozero.singboxfmt.ShadowsocksBean
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertFalse

class ConfigBuilderSupportDecisionTest {
    private val validRealityPublicKey = "AQIDBAUGBwgJCgsMDQ4PEBESExQVFhcYGRobHB0eHyA"

    @Test
    fun `tcp without header is supported`() {
        assertEquals(BeanSupportDecision.Supported, vless().apply { headerType = "none" }.supportDecision())
    }

    @Test
    fun `tcp http header is rejected until transport is implemented`() {
        val decision = vless().apply { headerType = "http" }.supportDecision()

        assertEquals(BeanSupportError.UNSUPPORTED_TCP_HEADER, assertIs<BeanSupportDecision.Unsupported>(decision).error)
    }

    @Test
    fun `xhttp and splithttp are rejected until the core implements them`() {
        listOf("xhttp", "splithttp").forEach { transport ->
            val decision = vless(type = transport).supportDecision()

            assertSupportError(BeanSupportError.CORE_UNSUPPORTED_XHTTP, decision)
        }
    }

    @Test
    fun `invalid reality public key is rejected`() {
        val decision = reality().apply { realityPublicKey = "invalid" }.supportDecision()

        assertSupportError(BeanSupportError.INVALID_REALITY_PUBLIC_KEY, decision)
    }

    @Test
    fun `invalid reality short id is rejected`() {
        val decision = reality().apply { realityShortId = "not-hex" }.supportDecision()

        assertSupportError(BeanSupportError.INVALID_REALITY_SHORT_ID, decision)
    }

    @Test
    fun `valid VLESS Reality TCP is supported and builds JSON`() {
        val bean = reality()

        assertEquals(BeanSupportDecision.Supported, bean.supportDecision())
        assertContains(ConfigBuilder.buildSingboxConfig(bean), "\"reality\":")
    }

    @Test
    fun `unknown VLESS flow is rejected`() {
        val decision = vless().apply { flow = "xtls-rprx-direct" }.supportDecision()

        assertSupportError(BeanSupportError.UNSUPPORTED_VLESS_FLOW, decision)
    }

    @Test
    fun `only stock V2Ray security modes are supported`() {
        listOf("", "none", "tls").forEach { security ->
            assertEquals(BeanSupportDecision.Supported, vless(security = security).supportDecision())
        }
        assertEquals(BeanSupportDecision.Supported, reality().supportDecision())
        listOf("xtls", "provider-security").forEach { security ->
            assertSupportError(BeanSupportError.UNSUPPORTED_SECURITY, vless(security = security).supportDecision())
        }
    }

    @Test
    fun `unsupported VLESS encryption is rejected`() {
        listOf("", "none").forEach { encryption ->
            assertEquals(
                BeanSupportDecision.Supported,
                vless().apply { this.encryption = encryption }.supportDecision(),
            )
        }
        assertSupportError(
            BeanSupportError.UNSUPPORTED_VLESS_ENCRYPTION,
            vless().apply { encryption = "aes-128-gcm" }.supportDecision(),
        )
    }

    @Test
    fun `shared VMess admission matches pinned native ciphers without silently replacing a rejected cipher`() {
        fun bean(cipher: String) = VMessBean().apply {
            uuid = "12345678-1234-1234-1234-123456789abc"
            serverAddress = "proxy.example.com"
            serverPort = 443
            type = "tcp"
            security = "none"
            encryption = cipher
        }
        val healthy = bean("auto")
        for (cipher in listOf("", "auto", "none", "zero", "aes-128-gcm", "chacha20-poly1305")) {
            assertEquals(BeanSupportDecision.Supported, ConfigBuilder.supportDecision(bean(cipher)))
        }
        for (cipher in listOf("aes-128-ctr", "unknown", "AES-128-GCM")) {
            val invalid = bean(cipher)
            assertSupportError(BeanSupportError.UNSUPPORTED_SECURITY, ConfigBuilder.supportDecision(invalid))
            val config = ConfigBuilder.buildSingboxAutoConfig(listOf(invalid, healthy))
            assertFalse(config.contains("\"proxy-1\""))
            assertFalse(config.contains(cipher))
        }
    }

    @Test
    fun `shared HTTP transports reject malformed native escapes but do not apply HTTP path semantics to gRPC`() {
        for (type in listOf("ws", "http", "h2", "httpupgrade")) {
            val valid = vless(type = type).apply { path = "/%FF?x=%2F#%25" }
            assertEquals(BeanSupportDecision.Supported, valid.supportDecision())
            for (bad in listOf("/%ZZ", "/ok?q=%", "/ok#%2G")) {
                assertSupportError(
                    BeanSupportError.UNSUPPORTED_TRANSPORT,
                    vless(type = type).apply { path = bad }.supportDecision(),
                )
            }
        }
        assertEquals(BeanSupportDecision.Supported, vless(type = "grpc").apply { path = "/%" }.supportDecision())
    }

    @Test
    fun `gRPC compatibility mode is rejected`() {
        val decision = vless(type = "grpc").apply { grpcServiceNameCompat = true }.supportDecision()

        assertSupportError(BeanSupportError.UNSUPPORTED_GRPC_COMPAT_MODE, decision)
    }

    @Test
    fun `VLESS vision suffix is rejected`() {
        val decision = vless().apply { flow = "xtls-rprx-vision-provider" }.supportDecision()

        assertSupportError(BeanSupportError.UNSUPPORTED_VLESS_FLOW, decision)
    }

    @Test
    fun `Shadowsocks plugin is rejected`() {
        val bean = ShadowsocksBean().apply {
            serverAddress = "proxy.example.com"
            serverPort = 443
            method = "aes-128-gcm"
            password = "secret"
            plugin = "unknown"
        }

        assertSupportError(BeanSupportError.UNSUPPORTED_SHADOWSOCKS_PLUGIN, ConfigBuilder.supportDecision(bean))
    }

    @Test
    fun `legacy raw transport builds canonical TCP without transport object`() {
        val json = ConfigBuilder.buildSingboxConfig(vless(type = " RAW "))

        assertFalse(json.contains("\"transport\""))
    }

    private fun assertSupportError(error: BeanSupportError, decision: BeanSupportDecision) {
        assertEquals(error, assertIs<BeanSupportDecision.Unsupported>(decision).error)
    }

    private fun VLESSBean.supportDecision(): BeanSupportDecision = ConfigBuilder.supportDecision(this)

    private fun reality(): VLESSBean = vless(security = "reality").apply {
        sni = "front.example.com"
        realityPublicKey = validRealityPublicKey
        realityShortId = "ab12"
    }

    private fun vless(
        type: String = "tcp",
        security: String = "none",
    ): VLESSBean = VLESSBean().apply {
        uuid = "12345678-1234-1234-1234-123456789abc"
        serverAddress = "proxy.example.com"
        serverPort = 443
        this.type = type
        this.security = security
    }
}
