package ru.ozero.singboxconfig

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.ShadowsocksBean
import ru.ozero.singboxfmt.TrojanBean
import ru.ozero.singboxfmt.VMessBean

class ConfigBuilderProtocolSupportOutcomeMatrixTest {
    @Test
    fun `each supported non VLESS protocol reaches its protocol-specific support branch`() {
        val supported = listOf(
            VMessBean().apply {
                serverAddress = "vmess.example"
                serverPort = 443
                uuid = "12345678-1234-1234-1234-123456789abc"
                security = "none"
            },
            TrojanBean().apply {
                serverAddress = "trojan.example"
                serverPort = 443
                password = "trojan-secret"
                security = "tls"
            },
            ShadowsocksBean().apply {
                serverAddress = "ss.example"
                serverPort = 8388
                method = "aes-128-gcm"
                password = "ss-secret"
            },
        )

        supported.forEach { bean ->
            assertEquals(BeanSupportDecision.Supported, ConfigBuilder.supportDecision(bean), bean.javaClass.simpleName)
            assertEquals(true, ConfigBuilder.buildChainConfig(bean, socksPort = 18_080).isNotBlank())
        }
    }

    @Test
    fun `Shadowsocks plugin and plugin options are rejected independently`() {
        val cases = listOf(
            shadowsocks().apply { plugin = "obfs-local" },
            shadowsocks().apply { pluginOpts = "mode=http" },
        )

        cases.forEach { bean ->
            val decision = ConfigBuilder.supportDecision(bean)
            assertTrue(decision is BeanSupportDecision.Unsupported)
            assertEquals(
                BeanSupportError.UNSUPPORTED_SHADOWSOCKS_PLUGIN,
                (decision as BeanSupportDecision.Unsupported).error,
            )
        }
    }

    private fun shadowsocks() = ShadowsocksBean().apply {
        serverAddress = "ss.example"
        serverPort = 8388
        method = "aes-128-gcm"
        password = "secret"
    }
}
