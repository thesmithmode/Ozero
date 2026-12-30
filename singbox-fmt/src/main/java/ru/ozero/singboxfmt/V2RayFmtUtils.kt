package ru.ozero.singboxfmt

import java.util.Base64 as JBase64

internal object V2RayFmtUtils {
    val publicKeyAliases = setOf(
        "pbk", "publicKey", "public-key", "public_key", "realityPublicKey", "reality_public_key",
    )
    val shortIdAliases = setOf("sid", "shortId", "short-id", "short_id", "realityShortId", "reality_short_id")
    val fingerprintAliases = setOf("fp", "fingerprint", "client-fingerprint", "client_fingerprint")
    val sniAliases = setOf("sni", "serverName", "servername", "server_name", "peer")
    val insecureAliases = setOf(
        "allowInsecure", "allow-insecure", "allow_insecure", "insecure", "skip-cert-verify", "skipCertVerify",
        "skip_cert_verify",
    )

    fun mapTransportType(raw: String): String = normalizeSingboxTransport(raw)

    fun parseSecurityParams(bean: StandardV2RayBean, parsed: UriCompat, defaultSecurity: String = "none") {
        val publicKey = parsed.firstQueryParameter(publicKeyAliases) ?: ""
        val shortId = parsed.firstQueryParameter(shortIdAliases) ?: ""
        val fingerprint = parsed.firstQueryParameter(fingerprintAliases) ?: ""
        val rawSecurity = parsed.getQueryParameter("security") ?: defaultSecurity
        bean.security = if (publicKey.isNotBlank()) "reality" else rawSecurity.trim().lowercase()
        bean.sni = parsed.firstQueryParameter(sniAliases) ?: ""
        bean.alpn = parsed.getQueryParameter("alpn") ?: ""
        bean.utlsFingerprint = fingerprint
        bean.realityPublicKey = publicKey
        bean.realityShortId = shortId
        bean.realityFingerprint = fingerprint.ifBlank { "chrome" }
        bean.allowInsecure = insecureAliases.any { parsed.getQueryParameter(it).isTruthy() }
    }

    fun parseTransportParams(bean: StandardV2RayBean, parsed: UriCompat) {
        bean.type = mapTransportType(parsed.firstQueryParameter("type", "network", "net") ?: "tcp")
        when (bean.type) {
            "ws", "httpupgrade" -> {
                bean.host = parsed.getQueryParameter("host") ?: ""
                bean.path = parsed.getQueryParameter("path") ?: "/"
            }
            "http" -> {
                bean.host = parsed.getQueryParameter("host") ?: ""
                bean.path = parsed.getQueryParameter("path") ?: "/"
            }
            "grpc" -> {
                bean.grpcServiceName =
                    parsed.firstQueryParameter(
                        "serviceName",
                        "service-name",
                        "service_name",
                        "grpc-service-name",
                        "grpc_service_name",
                    ) ?: ""
            }
            "tcp" -> parseTcpParams(bean, parsed)
        }
    }

    fun parseTcpParams(bean: StandardV2RayBean, parsed: UriCompat) {
        bean.headerType = parsed.firstQueryParameter("headerType", "header-type", "header_type") ?: "none"
        val host = parsed.getQueryParameter("host") ?: ""
        if (bean.headerType == "http") {
            bean.host = host
            bean.path = parsed.getQueryParameter("path") ?: "/"
        } else if (bean.security == "reality") {
            bean.host = host
        }
    }

    fun tryBase64Decode(text: String): String? {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return null
        val padded = padBase64(cleaned)
        return runCatching {
            JBase64.getUrlDecoder().decode(padded).toString(Charsets.UTF_8)
        }.getOrNull() ?: runCatching {
            JBase64.getMimeDecoder().decode(padded).toString(Charsets.UTF_8)
        }.getOrNull()
    }

    private fun padBase64(s: String): String {
        val rem = s.length % 4
        return if (rem == 0) s else s + "=".repeat(4 - rem)
    }

    private fun String?.isTruthy(): Boolean = when (this?.lowercase()) {
        "1", "true", "yes" -> true
        else -> false
    }
}

internal fun UriCompat.firstQueryParameter(vararg keys: String): String? =
    firstQueryParameter(keys.asList())

internal fun UriCompat.firstQueryParameter(keys: Collection<String>): String? =
    keys.firstNotNullOfOrNull { getQueryParameter(it)?.takeIf(String::isNotBlank) }
