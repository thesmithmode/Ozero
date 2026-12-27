package ru.ozero.singboxconfig

import java.net.URI

private const val DNS_LOCAL_TAG = "dns-local"

internal fun enterpriseDnsConfig(ipv6Enabled: Boolean): String {
    val strategy = if (ipv6Enabled) "" else ",\"strategy\":\"ipv4_only\""
    return "\"dns\":{\"servers\":[{\"type\":\"tcp\",\"tag\":\"dns-0\",\"server\":\"203.0.113.53\"," +
        "\"detour\":\"proxy\"}],\"final\":\"dns-0\"$strategy},"
}

internal fun dnsConfig(
    dnsServers: List<String>,
    detour: String?,
    ipv6Enabled: Boolean,
    tunnelDnsOnly: Boolean = false,
): String {
    val endpoints = dnsServers.mapNotNull { DnsEndpoint.parse(it, ipv6Enabled) }
    if (tunnelDnsOnly) {
        require(endpoints.isNotEmpty() && endpoints.size == dnsServers.size)
        require(endpoints.all { it.hasCanonicalLiteral() })
    }
    val finalTag = endpoints.indices.firstOrNull()?.let { "dns-$it" } ?: DNS_LOCAL_TAG
    val servers = buildList {
        if (!tunnelDnsOnly) add("{\"type\":\"local\",\"tag\":\"$DNS_LOCAL_TAG\"}")
        endpoints.mapIndexedTo(this) { index, endpoint -> dnsServer(endpoint, "dns-$index", detour) }
    }.joinToString(",")
    val strategy = if (ipv6Enabled) "" else ",\"strategy\":\"ipv4_only\""
    return "\"dns\":{\"servers\":[$servers],\"final\":${jsonString(finalTag)}$strategy},"
}

private fun String.isValidIpv4Dns(): Boolean {
    val parts = split('.')
    return parts.size == 4 &&
        parts.all { part ->
            part.isNotEmpty() && part.all(Char::isDigit) && part.toIntOrNull() in 0..255
        }
}

private fun String.isValidPlainIpv6Dns(): Boolean {
    if (!hasIpv6LiteralShape() || hasMalformedIpv6Colons()) return false
    if ('.' in this && !substringAfterLast(':').isValidIpv4Dns()) return false
    val compressed = "::" in this
    val sides = split("::", limit = 2)
    val groups = sides.sumOf(::ipv6GroupCount)
    val validParts = sides.all { it.hasValidIpv6Parts() }
    return validParts && if (compressed) groups < 8 else groups == 8
}

private fun String.hasIpv6LiteralShape(): Boolean =
    isNotEmpty() && '%' !in this && count { it == ':' } >= 2 && all { it.isIpv6LiteralCharacter() }

private fun String.hasMalformedIpv6Colons(): Boolean =
    ":::" in this || countSubstring("::") > 1 || hasUnpairedEdgeColon()

private fun String.hasUnpairedEdgeColon(): Boolean =
    startsWith(':') && !startsWith("::") || endsWith(':') && !endsWith("::")

private fun String.hasValidIpv6Parts(): Boolean {
    if (isEmpty()) return true
    return split(':').all { part ->
        if ('.' in part) part.isValidIpv4Dns() else part.length in 1..4 && part.all { it.isIpv6HexDigit() }
    }
}

private fun ipv6GroupCount(side: String): Int =
    if (side.isEmpty()) 0 else side.split(':').fold(0) { count, part -> count + if ('.' in part) 2 else 1 }

private fun String.countSubstring(value: String): Int = windowed(value.length).count { it == value }

private fun Char.isIpv6HexDigit(): Boolean = isDigit() || this in 'a'..'f' || this in 'A'..'F'

private fun Char.isIpv6LiteralCharacter(): Boolean = isIpv6HexDigit() || this == ':' || this == '.'

private fun dnsServer(endpoint: DnsEndpoint, tag: String, detour: String?): String = buildString {
    append('{')
    append("\"tag\":${jsonString(tag)},")
    append("\"type\":${jsonString(endpoint.type)},")
    append("\"server\":${jsonString(endpoint.server)}")
    endpoint.serverPort?.let { append(",\"server_port\":$it") }
    endpoint.path?.let { append(",\"path\":${jsonString(it)}") }
    if (endpoint.needsDomainResolver()) append(",\"domain_resolver\":${jsonString(DNS_LOCAL_TAG)}")
    detour?.let { append(",\"detour\":${jsonString(it)}") }
    append('}')
}

private data class DnsEndpoint(val type: String, val server: String, val serverPort: Int?, val path: String?) {
    fun needsDomainResolver(): Boolean =
        server.isDnsHostname()

    fun hasCanonicalLiteral(): Boolean {
        if (needsDomainResolver() || server.any { it.code > 127 }) return false
        if ('.' !in server) return true
        return server.substringAfterLast(':').split('.').all { it.toIntOrNull()?.toString() == it }
    }

    companion object {
        fun parse(value: String, ipv6Enabled: Boolean): DnsEndpoint? {
            val input = value.trim()
            if (input.isEmpty()) return null
            val endpoint = if ("://" in input) parseUri(input) else parseLiteral(input)
            return endpoint?.takeIf { ipv6Enabled || !it.server.isValidPlainIpv6Dns() }
        }

        private fun parseLiteral(input: String): DnsEndpoint? =
            input.takeIf { it.isValidIpv4Dns() || it.isValidPlainIpv6Dns() }
                ?.let { DnsEndpoint("udp", it, null, null) }

        private fun parseUri(input: String): DnsEndpoint? = runCatching {
            val uri = URI(input)
            val type = uri.scheme?.lowercase()?.takeIf { it in setOf("udp", "tls", "https") }
                ?: return@runCatching null
            if (uri.userInfo != null) return@runCatching null
            val host = uri.host?.removeSurrounding("[", "]")?.takeIf { it.isNotBlank() }
                ?: return@runCatching null
            val port = uri.port
            if (port != -1 && port !in 1..65_535) return@runCatching null
            val path = if (type == "https") {
                uri.rawPath.orEmpty().ifEmpty { "/dns-query" }.takeIf { it.startsWith('/') }
                    ?: return@runCatching null
            } else {
                null
            }
            DnsEndpoint(type, host, port.takeIf { it != -1 }, path)
        }.getOrNull()
    }
}

private fun String.isDnsHostname(): Boolean = !isValidIpv4Dns() && !isValidPlainIpv6Dns()
