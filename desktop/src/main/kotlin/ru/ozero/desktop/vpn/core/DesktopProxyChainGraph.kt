package ru.ozero.desktop.vpn.core

import org.json.JSONObject

/** Proves every dependency of a proxy reaches the inserted upstream, once per node. */
internal class DesktopProxyChainGraph(
    private val tags: Map<String, JSONObject>,
    private val proxies: Set<JSONObject>,
) {
    private val verified = mutableSetOf<JSONObject>()
    private val visiting = mutableSetOf<JSONObject>()

    fun validate() {
        for (proxy in proxies) validateFrom(proxy)
    }

    private fun validateFrom(start: JSONObject) {
        val pending = ArrayDeque<Pair<JSONObject, Boolean>>()
        pending.addLast(start to false)
        while (pending.isNotEmpty()) {
            val (node, finished) = pending.removeLast()
            if (finished) {
                visiting.remove(node)
                verified.add(node)
            } else if (node !in verified) {
                require(visiting.add(node)) { "sing-box outbound detour contains a cycle" }
                pending.addLast(node to true)
                for (dependency in dependencies(node)) pending.addLast(dependency to false)
            }
        }
    }

    private fun dependencies(node: JSONObject): List<JSONObject> {
        if (node in proxies) {
            val detour = node.opt("detour") as? String
                ?: throw IllegalArgumentException("sing-box outbound detour must be a string")
            if (detour == DesktopProxyChainConfig.UPSTREAM_TAG) return emptyList()
            return listOf(resolve(detour))
        }
        require(node.optString("type") in setOf("selector", "urltest")) {
            "sing-box outbound detour bypasses the chain"
        }
        val members = node.optJSONArray("outbounds")
            ?: throw IllegalArgumentException("sing-box outbound group has no members")
        require(members.length() > 0) { "sing-box outbound group has no members" }
        return (0 until members.length()).map { index ->
            val tag = members.opt(index) as? String
                ?: throw IllegalArgumentException("sing-box outbound group member must be a string")
            resolve(tag)
        }
    }

    private fun resolve(tag: String): JSONObject = tags[tag]
        ?: throw IllegalArgumentException("sing-box outbound detour is unknown")
}
