package ru.ozero.desktop.engines.singbox

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.IDN
import java.util.ArrayDeque
import java.util.LinkedHashSet
import java.util.Locale

/** Compare JSON numbers before conversion can round a fraction or wrap a large integer. */
internal fun Number.exactSingboxInt(): Int = try {
    toString().toBigDecimal().intValueExact()
} catch (_: ArithmeticException) {
    throw IllegalArgumentException("Expected an exact integer in the sing-box configuration.")
}

/** Go JSON accepts aliases that the JVM parser treats as distinct keys. Do not admit hidden network overrides. */
internal fun requireCanonicalSingboxFields(owner: JSONObject, vararg fields: String) {
    val hasAlias = owner.keys().asSequence().any { key ->
        fields.any { it != key && it.equals(key, ignoreCase = true) }
    }
    require(!hasAlias) { "Use canonical sing-box networking field names" }
}

data class SingboxDesktopConfigInspection(
    val sourceJson: String,
    val socksHost: String,
    val socksPort: Int,
    val upstreamHosts: List<String>,
) {
    override fun toString(): String = "SingboxDesktopConfigInspection(config=redacted)"
}

object SingboxDesktopConfigInspector {
    private val nonEndpointTypes = setOf("direct", "block", "dns", "selector", "urltest")

    fun inspect(sourceJson: String): SingboxDesktopConfigInspection {
        require(sourceJson.isNotBlank()) { "sing-box configuration is empty" }
        val root = try {
            JSONObject(sourceJson)
        } catch (_: JSONException) {
            // Parser exception messages can include fragments of sourceJson. Do not retain it as a cause.
            throw IllegalArgumentException("Invalid sing-box JSON")
        }

        // The native Go decoder accepts case aliases (for example Experimental). Keep its
        // networking interpretation identical to the JSON inspector instead of allowing hidden fields.
        requireCanonicalSingboxFields(root, "inbounds", "outbounds", "endpoints", "experimental", "route", "dns")
        val inboundArray = root.opt("inbounds") as? JSONArray
            ?: throw IllegalArgumentException("sing-box inbounds must be an array")
        // Ozero owns the TUN and the single loopback ingress. Starting other listeners from an
        // imported profile would bypass its routing/lifecycle ownership (including LAN exposure).
        require(inboundArray.length() == 1) { "A desktop sing-box profile must contain only one SOCKS inbound" }
        val socksInbound = inboundArray.opt(0) as? JSONObject
            ?: throw IllegalArgumentException("sing-box inbound entries must be objects")
        requireCanonicalSingboxFields(
            socksInbound, "type", "listen", "listen_port", "users", "auth", "username", "password",
        )
        require(socksInbound.opt("type") == "socks") { "Exactly one SOCKS inbound is required" }
        require(
            !socksInbound.has("users") &&
                !socksInbound.has("auth") &&
                !socksInbound.has("username") &&
                !socksInbound.has("password")
        ) { "SOCKS authentication is not supported by the desktop tunnel" }
        val socksHost = normalizeLoopbackListen(socksInbound.opt("listen"))
        val socksPort = parsePort(socksInbound.opt("listen_port"))
        rejectIndependentControlListeners(root)

        val outboundArray = root.opt("outbounds") as? JSONArray
            ?: throw IllegalArgumentException("sing-box outbounds must be an array")
        val upstreamHosts = LinkedHashSet<String>()
        for (index in 0 until outboundArray.length()) {
            val outbound = outboundArray.opt(index) as? JSONObject
                ?: throw IllegalArgumentException("sing-box outbound entries must be objects")
            requireCanonicalSingboxFields(outbound, "type", "server", "domain_resolver")
            val type = outbound.opt("type") as? String
                ?: throw IllegalArgumentException("sing-box outbound type must be a string")
            require(type.isNotBlank()) { "sing-box outbound type must not be empty" }
            collectUpstreamHosts(outbound, upstreamHosts)
        }
        collectEndpointHosts(root.optJSONArray("endpoints"), upstreamHosts)
        require(upstreamHosts.isNotEmpty()) { "sing-box configuration has no explicit upstream servers" }

        return SingboxDesktopConfigInspection(
            sourceJson = sourceJson,
            socksHost = socksHost,
            socksPort = socksPort,
            upstreamHosts = upstreamHosts.toList(),
        )
    }

    private fun rejectIndependentControlListeners(root: JSONObject) {
        val experimental = root.optJSONObject("experimental") ?: return
        requireCanonicalSingboxFields(experimental, "clash_api", "v2ray_api")
        val clash = experimental.optJSONObject("clash_api")
        if (clash != null) {
            requireCanonicalSingboxFields(clash, "external_controller", "external_ui", "external_ui_download_url")
        }
        require(clash == null || clash.optString("external_controller").isBlank()) {
            "Desktop sing-box profiles must not open a Clash control listener"
        }
        require(
            clash == null ||
                (clash.optString("external_ui").isBlank() && clash.optString("external_ui_download_url").isBlank())
        ) {
            "Desktop sing-box profiles must not serve or download an external control UI"
        }
        val v2ray = experimental.optJSONObject("v2ray_api")
        if (v2ray != null) requireCanonicalSingboxFields(v2ray, "listen")
        require(v2ray == null || v2ray.optString("listen").isBlank()) {
            "Desktop sing-box profiles must not open a V2Ray control listener"
        }
    }

    private fun parsePort(value: Any?): Int {
        val number = value as? Number
            ?: throw IllegalArgumentException("SOCKS listen_port must be an integer")
        val numeric = number.exactSingboxInt()
        require(numeric in 1..65_535) {
            "SOCKS listen_port must be between 1 and 65535"
        }
        return numeric
    }

    private fun collectEndpointHosts(endpoints: JSONArray?, hosts: MutableSet<String>) {
        if (endpoints == null) return
        for (index in 0 until endpoints.length()) {
            val endpoint = endpoints.optJSONObject(index)
                ?: throw IllegalArgumentException("sing-box endpoint entries must be objects")
            requireCanonicalSingboxFields(endpoint, "type", "server", "domain_resolver", "peers")
            collectUpstreamHosts(endpoint, hosts)
            if (endpoint.optString("type") == "wireguard") collectWireGuardPeers(endpoint, hosts)
        }
    }

    private fun collectWireGuardPeers(endpoint: JSONObject, hosts: MutableSet<String>) {
        val peers = endpoint.optJSONArray("peers") ?: return
        for (index in 0 until peers.length()) {
            val peer = peers.optJSONObject(index) ?: continue
            requireCanonicalSingboxFields(peer, "address")
            val address = peer.opt("address") as? String ?: continue
            if (address.isNotEmpty()) hosts += normalizeEndpointHost(address)
        }
    }

    private fun normalizeLoopbackListen(value: Any?): String {
        val host = value as? String
            ?: throw IllegalArgumentException("SOCKS listen must be an explicit loopback address")
        require(host.isNotBlank() && host == host.trim()) {
            "SOCKS listen must be an explicit loopback address"
        }
        if (host.equals("localhost", ignoreCase = true)) return "127.0.0.1"
        normalizeIpv4(host)?.let { address ->
            require(address.substringBefore('.').toInt() == 127) {
                "SOCKS listen must use a loopback address"
            }
            return address
        }
        val ipv6 = parseIpv6(host)
        if (ipv6 != null && ipv6 == LOOPBACK_IPV6_GROUPS) return "::1"
        throw IllegalArgumentException("SOCKS listen must use 127/8, localhost, or ::1")
    }

    private fun collectUpstreamHosts(outbound: JSONObject, hosts: MutableSet<String>) {
        val protocol = outbound.optString("type").lowercase(Locale.ROOT)
        require(protocol != "openconnect" && protocol != "ikev2-client") {
            "Import a single VPN endpoint without native sing-box configuration"
        }
        val pending = ArrayDeque<Any>()
        pending.addLast(outbound)
        while (pending.isNotEmpty()) {
            when (val current = pending.removeLast()) {
                is JSONObject -> {
                    val type = (current.opt("type") as? String)?.lowercase(Locale.ROOT)
                    if (type != null && type in nonEndpointTypes) continue
                    if (current.has("server")) {
                        val server = current.opt("server") as? String
                            ?: throw IllegalArgumentException("sing-box outbound server must be a string")
                        hosts += normalizeEndpointHost(server)
                    }
                    val keys = current.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        // The resolver's server is a DNS tag, not a network endpoint.
                        if (key == "domain_resolver") continue
                        when (val value = current.opt(key)) {
                            is JSONObject -> pending.addLast(value)
                            is JSONArray -> pending.addLast(value)
                        }
                    }
                }
                is JSONArray -> {
                    for (index in current.length() - 1 downTo 0) {
                        when (val value = current.opt(index)) {
                            is JSONObject -> pending.addLast(value)
                            is JSONArray -> pending.addLast(value)
                        }
                    }
                }
            }
        }
    }

    private fun normalizeEndpointHost(value: String): String {
        require(value.isNotBlank() && value == value.trim()) {
            "sing-box outbound server must not be empty"
        }
        require('%' !in value) { "Scoped IP endpoints are not supported" }
        normalizeIpv4(value)?.let { return it }
        parseIpv6(value)?.let { address ->
            return address.joinToString(":") { it.toString(16) }
        }
        require(!value.matches(Regex("[0-9.]+"))) { "Invalid numeric sing-box outbound server" }

        val withoutRootDot = value.removeSuffix(".")
        require(withoutRootDot.isNotEmpty() && withoutRootDot.length <= 253) {
            "Invalid sing-box outbound server"
        }
        val ascii = try {
            IDN.toASCII(withoutRootDot, IDN.USE_STD3_ASCII_RULES).lowercase(Locale.ROOT)
        } catch (_: IllegalArgumentException) {
            // Some IDN error messages include the invalid input hostname.
            throw IllegalArgumentException("Invalid sing-box outbound server")
        }
        require(
            ascii.length <= 253 &&
                ascii.split('.').all { label ->
                    label.length in 1..63 &&
                        label.first().isLetterOrDigit() &&
                        label.last().isLetterOrDigit()
                }
        ) { "Invalid sing-box outbound server" }
        return ascii
    }

    private fun normalizeIpv4(value: String): String? {
        return parseIpv4(value)?.joinToString(".")
    }

    internal fun parseIpv4(value: String): List<Int>? {
        if (value.count { it == '.' } != 3) return null
        return value.split('.').map { octet ->
            if (!IPV4_OCTET.matches(octet)) return null
            octet.toInt().takeIf { it <= 255 } ?: return null
        }
    }

    private fun parseIpv6(value: String): List<Int>? {
        if (!isValidIpv6Syntax(value)) return null
        val compressionIndex = value.indexOf("::")

        val leftText = if (compressionIndex >= 0) value.substring(0, compressionIndex) else value
        val rightText = if (compressionIndex >= 0) value.substring(compressionIndex + 2) else ""
        val leftParts = leftText.split(':').filter(String::isNotEmpty)
        val rightParts = rightText.split(':').filter(String::isNotEmpty)
        if (compressionIndex >= 0 && leftParts.any { '.' in it }) return null
        val leftGroups = parseIpv6Groups(leftParts) ?: return null
        val rightGroups = parseIpv6Groups(rightParts) ?: return null
        val explicitCount = leftGroups.size + rightGroups.size
        val groups = if (compressionIndex >= 0) {
            val zeroCount = 8 - explicitCount
            if (zeroCount < 1) return null
            leftGroups + List(zeroCount) { 0 } + rightGroups
        } else {
            if (explicitCount != 8) return null
            leftGroups
        }
        return groups.takeIf { it.size == 8 }
    }

    private fun isValidIpv6Syntax(value: String): Boolean {
        if (':' !in value || value.any { it !in "0123456789abcdefABCDEF:." } || ":::" in value) {
            return false
        }
        if (value.startsWith(':') && !value.startsWith("::")) return false
        if (value.endsWith(':') && !value.endsWith("::")) return false
        val compressionIndex = value.indexOf("::")
        return compressionIndex < 0 || value.indexOf("::", compressionIndex + 2) < 0
    }

    private fun parseIpv6Groups(parts: List<String>): List<Int>? {
        val groups = mutableListOf<Int>()
        for ((index, part) in parts.withIndex()) {
            if ('.' in part) {
                if (index != parts.lastIndex) return null
                val octets = parseIpv4(part) ?: return null
                groups += (octets[0] shl 8) or octets[1]
                groups += (octets[2] shl 8) or octets[3]
            } else {
                if (part.length !in 1..4 || part.any { it.digitToIntOrNull(16) == null }) return null
                groups += part.toInt(16)
            }
        }
        return groups
    }

    private val IPV4_OCTET = Regex("0|[1-9][0-9]{0,2}")
    private val LOOPBACK_IPV6_GROUPS = listOf(0, 0, 0, 0, 0, 0, 0, 1)
}
