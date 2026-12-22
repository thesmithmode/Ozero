package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class SingboxDesktopIpv4ConfigTest {
    @Test
    fun `IPv4 runtime restricts DNS and destinations without changing imported profile`() {
        val source = profileJson()
        val profile = SingboxDesktopProfile.parse(source)
        assertEquals(source, profile.runtimeJson(true))
        val config = JSONObject(profile.runtimeJson(false))
        val dns = config.getJSONObject("dns")
        assertEquals("ipv4_only", dns.getString("strategy"))
        val dnsRules = dns.getJSONArray("rules")
        assertEquals("AAAA", dnsRules.getJSONObject(0).getJSONArray("query_type").getString(0))
        assertEquals("ipv4_only", dnsRules.getJSONObject(1).getJSONArray("rules").getJSONObject(0).getString("strategy"))
        val route = config.getJSONObject("route")
        assertEquals("ipv4_only", route.getJSONObject("default_domain_resolver").getString("strategy"))
        assertEquals("::/0", route.getJSONArray("rules").getJSONObject(0).getJSONArray("ip_cidr").getString(0))
        assertEquals("reject", route.getJSONArray("rules").getJSONObject(0).getString("action"))
        assertEquals("ipv4_only", route.getJSONArray("rules").getJSONObject(1).getString("strategy"))
        val outbound = config.getJSONArray("outbounds").getJSONObject(0)
        assertEquals("bootstrap", outbound.getJSONObject("domain_resolver").getString("server"))
        assertEquals("ipv4_only", outbound.getJSONObject("domain_resolver").getString("strategy"))
        assertFalse(outbound.has("inet6_bind_address"))
        assertEquals(source, profile.sourceJson)
    }

    @Test
    fun `IPv6 upstream is rejected only for IPv4 runtime`() {
        for (source in listOf(profileJson(server = "2001:db8::1"), profileJson(dnsServer = "2001:db8::2"))) {
            val profile = SingboxDesktopProfile.parse(source)
            assertEquals(source, profile.runtimeJson(true))
            assertThrows(IllegalArgumentException::class.java) { profile.runtimeJson(false) }
            assertEquals(source, profile.sourceJson)
        }
    }

    private fun profileJson(server: String = "proxy.example", dnsServer: String = "1.1.1.1") = """
        {
          "inbounds":[{"type":"socks","listen":"127.0.0.1","listen_port":1080}],
          "outbounds":[{"type":"socks","server":"$server","server_port":1080,
                        "domain_resolver":"bootstrap","inet6_bind_address":"::1"}],
          "dns":{"servers":[{"type":"udp","tag":"bootstrap","server":"$dnsServer"}],
                 "rules":[{"type":"logical","rules":[{"domain":["example.org"],"strategy":"prefer_ipv6"}]}]},
          "route":{"default_domain_resolver":{"server":"bootstrap","strategy":"prefer_ipv6"},
                   "rules":[{"action":"resolve","strategy":"prefer_ipv6"}]}
        }
    """.trimIndent()
}
