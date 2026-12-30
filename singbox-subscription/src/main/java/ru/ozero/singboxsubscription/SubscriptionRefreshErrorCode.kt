package ru.ozero.singboxsubscription

object SubscriptionRefreshErrorCode {
    const val TLS_CERTIFICATE = "tls_certificate"
    const val TIMEOUT = "timeout"
    const val DNS = "dns"
    const val HTTP = "http"
    const val NO_PROFILES = "no_profiles"
    const val BODY_TOO_LARGE = "body_too_large"
    const val INVALID_URL = "invalid_url"
    const val NETWORK = "network"
    const val UNKNOWN = "unknown"

    private val knownCodes = setOf(
        TLS_CERTIFICATE, TIMEOUT, DNS, HTTP, NO_PROFILES, BODY_TOO_LARGE, INVALID_URL, NETWORK, UNKNOWN,
    )

    fun safeCode(value: String?): String = value?.takeIf { it in knownCodes } ?: UNKNOWN
}
