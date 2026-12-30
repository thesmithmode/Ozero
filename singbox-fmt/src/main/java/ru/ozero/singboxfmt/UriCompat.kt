package ru.ozero.singboxfmt

import java.net.URI
import java.net.URLDecoder

internal class UriCompat private constructor(private val raw: String) {

    private val uri: URI? = runCatching { URI(raw) }.getOrNull()
    private val authorityFallback: ParsedAuthority? = runCatching { parseAuthorityFallback() }.getOrNull()
    val queryEntries: List<Pair<String, String>> by lazy { parseQuery(uri?.rawQuery ?: rawQueryFallback()) }
    private val queryParams: Map<String, String> by lazy { queryEntries.toMap() }
    private val parsedPort: Int get() = uri?.port ?: -1
    private val parsedHost: String? get() = uri?.host
    private val parsedUserInfo: String? get() = uri?.userInfo

    val host: String? get() = (parsedHost ?: authorityFallback?.host)?.removeSurrounding("[", "]")
    val port: Int get() = if (parsedPort > 0) parsedPort else authorityFallback?.port ?: -1
    val userInfo: String? get() = parsedUserInfo ?: authorityFallback?.userInfo
    val fragment: String? get() = uri?.fragment ?: rawFragmentFallback()

    fun getQueryParameter(key: String): String? = queryParams[key]

    companion object {
        fun parse(uriString: String): UriCompat = UriCompat(uriString)

        private fun UriCompat.parseAuthorityFallback(): ParsedAuthority? {
            val schemeEnd = raw.indexOf("://")
            if (schemeEnd < 0) return null
            val pathStart = raw.indexOf('/', startIndex = schemeEnd + 3)
                .let { if (it < 0) Int.MAX_VALUE else it }
            val queryStart = raw.indexOf('?', startIndex = schemeEnd + 3)
                .let { if (it < 0) Int.MAX_VALUE else it }
            val fragmentStart = raw.indexOf('#', startIndex = schemeEnd + 3)
                .let { if (it < 0) Int.MAX_VALUE else it }
            val authorityEnd = minOf(pathStart, queryStart, fragmentStart, raw.length)
            if (authorityEnd <= schemeEnd + 3) return null

            val authority = raw.substring(schemeEnd + 3, authorityEnd)
            val atIdx = authority.lastIndexOf('@')
            val userInfo = if (atIdx >= 0) authority.take(atIdx) else null
            val hostPort = if (atIdx >= 0) authority.substring(atIdx + 1) else authority

            if (hostPort.isBlank()) return null
            val (host, port) = parseHostPort(hostPort)

            return ParsedAuthority(
                userInfo = userInfo?.takeIf { it.isNotBlank() }?.let(::decodeUserInfo),
                host = host.takeIf { it.isNotBlank() },
                port = port,
            )
        }

        private fun parseHostPort(hostPort: String): Pair<String, Int> {
            if (hostPort.startsWith("[")) {
                val close = hostPort.indexOf(']')
                if (close <= 0) return hostPort to -1
                val host = hostPort.substring(1, close)
                val port = if (hostPort.length > close + 1 && hostPort[close + 1] == ':') {
                    hostPort.substring(close + 2).toIntOrNull() ?: -1
                } else {
                    -1
                }
                return host to port
            }
            val lastColon = hostPort.lastIndexOf(':')
            if (lastColon < 0) return hostPort to -1
            val candidate = hostPort.substring(lastColon + 1)
            if (candidate.isBlank() || !candidate.all { it.isDigit() }) return hostPort to -1
            return hostPort.substring(0, lastColon) to (candidate.toIntOrNull() ?: -1)
        }

        private fun UriCompat.rawQueryFallback(): String? {
            val queryStart = raw.indexOf('?')
            if (queryStart < 0) return null
            val fragmentStart = raw.indexOf('#', startIndex = queryStart + 1)
            return if (fragmentStart < 0) {
                raw.substring(queryStart + 1)
            } else {
                raw.substring(queryStart + 1, fragmentStart)
            }
        }

        private fun UriCompat.rawFragmentFallback(): String? {
            val fragmentStart = raw.indexOf('#')
            if (fragmentStart < 0) return null
            return raw.substring(fragmentStart + 1)
        }

        private fun parseQuery(rawQuery: String?): List<Pair<String, String>> {
            if (rawQuery.isNullOrEmpty()) return emptyList()
            val result = mutableListOf<Pair<String, String>>()
            for (pair in rawQuery.split('&')) {
                if (pair.isEmpty()) continue
                val eqIdx = pair.indexOf('=')
                if (eqIdx < 0) {
                    result.add(decode(pair) to "")
                } else {
                    result.add(decode(pair.substring(0, eqIdx)) to decode(pair.substring(eqIdx + 1)))
                }
            }
            return result
        }

        private fun decode(s: String): String =
            runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

        private fun decodeUserInfo(s: String): String =
            runCatching { URLDecoder.decode(s.replace("+", "%2B"), "UTF-8") }.getOrDefault(s)
    }

    private data class ParsedAuthority(
        val userInfo: String?,
        val host: String?,
        val port: Int,
    )
}
