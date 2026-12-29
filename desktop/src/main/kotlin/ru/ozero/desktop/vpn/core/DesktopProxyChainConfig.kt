package ru.ozero.desktop.vpn.core

import org.json.JSONArray
import org.json.JSONObject

internal object DesktopProxyChainConfig {
    const val UPSTREAM_TAG = "ozero-chain-upstream"
    private val nonProxyTypes = setOf("direct", "block", "dns", "selector", "urltest")

    fun withSocksUpstream(configJson: String, host: String, port: Int): String {
        require(host == "127.0.0.1" || host == "::1") { "Chain upstream must be loopback" }
        require(port in 1..65_535) { "Chain upstream port is invalid" }
        val root = JSONObject(configJson)
        val outbounds = root.opt("outbounds") as? JSONArray
            ?: throw IllegalArgumentException("sing-box outbounds must be an array")
        val tags = mutableMapOf<String, JSONObject>()
        val proxies = mutableSetOf<JSONObject>()
        var changed = 0
        for (index in 0 until outbounds.length()) {
            val outbound = outbounds.opt(index) as? JSONObject
                ?: throw IllegalArgumentException("sing-box outbound entries must be objects")
            val tag = outbound.optString("tag")
            if (tag.isNotEmpty()) {
                require(tag != UPSTREAM_TAG && tags.put(tag, outbound) == null) {
                    "sing-box outbound tags must be unique and must not use the chain upstream tag"
                }
            }
            if (outbound.optString("type") in nonProxyTypes || !outbound.has("server")) continue
            proxies += outbound
            if (outbound.has("detour")) {
                require(outbound.opt("detour") != UPSTREAM_TAG) {
                    "sing-box outbound must not reference the reserved chain upstream tag"
                }
            } else {
                outbound.put("detour", UPSTREAM_TAG)
                changed++
            }
        }
        require(changed > 0) { "sing-box profile has no proxy outbound to chain" }
        DesktopProxyChainGraph(tags, proxies).validate()
        outbounds.put(
            JSONObject().put("type", "socks").put("tag", UPSTREAM_TAG)
                .put("server", host).put("server_port", port),
        )
        return root.toString()
    }
}
