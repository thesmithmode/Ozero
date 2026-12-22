package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class DesktopSingboxChainConfigTest {
    @Test
    fun `profile chain routes selected outbound through wrappers in declared order`() {
        val chain = JSONObject(
            DesktopSingboxChainConfig.build(profile("selected"), listOf(profile("first"), profile("second"))),
        )
        val outbounds = chain.getJSONArray("outbounds")

        assertEquals("first", outbounds.getJSONObject(0).getString("server"))
        assertEquals("ozero-chain-0", outbounds.getJSONObject(0).getString("tag"))
        assertEquals("second", outbounds.getJSONObject(1).getString("server"))
        assertEquals("ozero-chain-0", outbounds.getJSONObject(1).getString("detour"))
        assertEquals("selected", outbounds.getJSONObject(2).getString("server"))
        assertEquals("ozero-chain-1", outbounds.getJSONObject(2).getString("detour"))
        assertEquals("proxy", chain.getJSONObject("route").getString("final"))
    }

    @Test
    fun `empty chain preserves imported profile byte content`() {
        val profile = profile("single")

        assertEquals(profile, DesktopSingboxChainConfig.build(profile, emptyList()))
    }

    @Test
    fun `IPv4 runtime preserves chained DNS rules behind the AAAA guard`() {
        val selected = JSONObject(profile("selected")).apply {
            getJSONArray("inbounds").getJSONObject(0)
                .put("listen", "127.0.0.1").put("listen_port", 1080)
            getJSONArray("outbounds").getJSONObject(0).put("server_port", 443)
            put(
                "dns",
                JSONObject()
                    .put(
                        "servers",
                        JSONArray().put(JSONObject().put("type", "udp").put("tag", "dns").put("server", "1.1.1.1")),
                    )
                    .put(
                        "rules",
                        JSONArray().put(
                            JSONObject()
                                .put("domain", JSONArray().put("example.org"))
                                .put("server", "dns")
                                .put("strategy", "prefer_ipv6"),
                        ),
                    ),
            )
        }.toString()
        val chain = DesktopSingboxChainConfig.build(selected, listOf(profile("wrapper")))
        val imported = SingboxDesktopProfile.parse(chain)
        val runtime = JSONObject(imported.runtimeJson(ipv6Enabled = false))
        val dns = runtime.getJSONObject("dns")
        val rules = dns.getJSONArray("rules")

        assertEquals(chain, imported.sourceJson)
        assertEquals(chain, imported.runtimeJson(ipv6Enabled = true))
        assertEquals("ipv4_only", dns.getString("strategy"))
        assertEquals("proxy", dns.getJSONArray("servers").getJSONObject(0).getString("detour"))
        assertEquals(2, rules.length())
        assertEquals("AAAA", rules.getJSONObject(0).getJSONArray("query_type").getString(0))
        assertEquals("predefined", rules.getJSONObject(0).getString("action"))
        assertEquals("NOERROR", rules.getJSONObject(0).getString("rcode"))
        assertEquals("example.org", rules.getJSONObject(1).getJSONArray("domain").getString(0))
        assertFalse(rules.getJSONObject(1).has("strategy"))
        assertEquals("dns", rules.getJSONObject(1).getString("server"))
        val originalRule = JSONObject(chain).getJSONObject("dns").getJSONArray("rules").getJSONObject(0)
        assertEquals("prefer_ipv6", originalRule.getString("strategy"))
    }

    @Test
    fun `empty engine chain rejects routes that bypass the selected proxy`() {
        val bypassing = JSONObject(profile("selected"))
            .put(
                "route",
                JSONObject()
                    .put("final", "proxy")
                    .put(
                        "rules",
                        org.json.JSONArray().put(
                            JSONObject()
                                .put("action", "route")
                                .put("outbound", "direct")
                        )
                    )
            )
            .toString()

        assertThrows(java.io.IOException::class.java) {
            DesktopSingboxChainConfig.build(bypassing, emptyList())
        }
    }

    @Test
    fun `chain rejects profiles with extra outbounds or nested route bypass`() {
        val unsupported = JSONObject(profile("wrapper"))
            .put(
                "outbounds",
                JSONObject(profile("wrapper")).getJSONArray("outbounds")
                    .put(JSONObject().put("type", "direct").put("tag", "bypass"))
            )
            .toString()
        val bypassing = JSONObject(profile("selected"))
            .put(
                "route",
                JSONObject()
                    .put("final", "proxy")
                    .put(
                        "rules",
                        org.json.JSONArray().put(
                            JSONObject()
                                .put("type", "logical")
                                .put(
                                    "rules",
                                    org.json.JSONArray().put(
                                        JSONObject()
                                            .put("action", "route")
                                            .put("outbound", "direct")
                                    )
                                )
                        )
                    )
            )
            .toString()

        assertThrows(java.io.IOException::class.java) {
            DesktopSingboxChainConfig.build(profile("selected"), listOf(unsupported))
        }
        assertThrows(java.io.IOException::class.java) {
            DesktopSingboxChainConfig.build(bypassing, listOf(profile("wrapper")))
        }
    }

    @Test
    fun `chain bounds wrapper count`() {
        assertThrows(IllegalArgumentException::class.java) {
            DesktopSingboxChainConfig.build(profile("selected"), List(9) { profile("wrapper-$it") })
        }
    }

    @Test
    fun `chain accepts the maximum wrappers and rewrites dns detours except local`() {
        val selected = JSONObject(profile("selected")).apply {
            put(
                "dns",
                JSONObject().put(
                    "servers",
                    org.json.JSONArray()
                        .put(JSONObject().put("type", "udp").put("tag", "remote"))
                        .put(JSONObject().put("type", "local").put("tag", "local")),
                ),
            )
        }.toString()

        val config = JSONObject(
            DesktopSingboxChainConfig.build(selected, List(8) { profile("wrapper-$it") }),
        )
        val outbounds = config.getJSONArray("outbounds")
        val dnsServers = config.getJSONObject("dns").getJSONArray("servers")

        assertEquals(10, outbounds.length())
        assertEquals("ozero-chain-7", outbounds.getJSONObject(7).getString("tag"))
        assertEquals("ozero-chain-6", outbounds.getJSONObject(7).getString("detour"))
        assertEquals("ozero-chain-7", outbounds.getJSONObject(8).getString("detour"))
        assertEquals("proxy", dnsServers.getJSONObject(0).getString("detour"))
        assertFalse(dnsServers.getJSONObject(1).has("detour"))
    }

    @Test
    fun `chain rejects invalid JSON route and outbound envelopes`() {
        val missingRoute = JSONObject(profile("selected")).apply { remove("route") }.toString()
        val wrongFinal = JSONObject(profile("selected"))
            .put("route", JSONObject().put("final", "direct"))
            .toString()
        val missingOutbounds = JSONObject(profile("selected")).apply { remove("outbounds") }.toString()
        val invalidOutbound = JSONObject(profile("selected"))
            .put("outbounds", org.json.JSONArray().put("proxy"))
            .toString()

        listOf("not-json", missingRoute, wrongFinal, missingOutbounds, invalidOutbound).forEach { invalid ->
            assertThrows(java.io.IOException::class.java) {
                DesktopSingboxChainConfig.build(invalid, listOf(profile("wrapper")))
            }
        }
    }

    @Test
    fun `chain requires exactly one proxy and wrapper profiles have one direct outbound`() {
        val missingProxy = JSONObject(profile("selected"))
            .put(
                "outbounds",
                org.json.JSONArray().put(JSONObject().put("type", "direct").put("tag", "direct")),
            )
            .toString()
        val duplicateProxy = JSONObject(profile("selected"))
            .put(
                "outbounds",
                org.json.JSONArray()
                    .put(JSONObject().put("type", "socks").put("tag", "proxy"))
                    .put(JSONObject().put("type", "socks").put("tag", "proxy")),
            )
            .toString()
        val duplicateDirect = JSONObject(profile("wrapper"))
            .put(
                "outbounds",
                JSONObject(profile("wrapper")).getJSONArray("outbounds")
                    .put(JSONObject().put("type", "direct").put("tag", "direct")),
            )
            .toString()

        listOf(missingProxy, duplicateProxy, duplicateDirect).forEach { invalid ->
            assertThrows(java.io.IOException::class.java) {
                DesktopSingboxChainConfig.build(profile("selected"), listOf(invalid))
            }
        }
    }

    private fun profile(server: String): String = JSONObject()
        .put("inbounds", org.json.JSONArray().put(JSONObject().put("type", "socks").put("tag", "socks-in")))
        .put(
            "outbounds",
            org.json.JSONArray()
                .put(JSONObject().put("type", "shadowsocks").put("tag", "proxy").put("server", server))
                .put(JSONObject().put("type", "direct").put("tag", "direct"))
        )
        .put("route", JSONObject().put("final", "proxy"))
        .toString()
}
