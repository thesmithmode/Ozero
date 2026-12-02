package ru.ozero.desktop.engines.singbox

import org.json.JSONObject
import org.junit.jupiter.api.Assertions.assertEquals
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
