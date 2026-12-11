package ru.ozero.singboxconfig

import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.VLESSBean
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class ConfigBuilderDnsAndAutoLimitEdgesTest {
    @Test
    fun `auto config rejects JSON that crosses the configured size limit`() {
        val beans = List(50) { index ->
            VLESSBean().apply {
                serverAddress = "edge-$index-${"x".repeat(11_000)}"
                serverPort = 443
                uuid = "00000000-0000-0000-0000-${index.toString().padStart(12, '0')}"
                type = "tcp"
                security = "none"
            }
        }

        val error = assertFailsWith<IllegalArgumentException> {
            ConfigBuilder.buildSingboxAutoConfig(beans)
        }

        assertContains(error.message.orEmpty(), "auto-select config is too large")
    }

    @Test
    fun `DNS ignores an unsupported scheme and supplies the default DoH path`() {
        val bean = VLESSBean().apply {
            serverAddress = "proxy.example.com"
            serverPort = 443
            uuid = "00000000-0000-0000-0000-000000000001"
            type = "tcp"
            security = "none"
        }

        val json = ConfigBuilder.buildSingboxConfig(
            bean,
            dnsServers = listOf("quic://dns.example:853", "HTTPS://secure.example"),
        )

        assertFalse(json.contains("quic"))
        assertContains(json, "\"type\":\"https\",\"server\":\"secure.example\"")
        assertContains(json, "\"path\":\"/dns-query\"")
    }
}
