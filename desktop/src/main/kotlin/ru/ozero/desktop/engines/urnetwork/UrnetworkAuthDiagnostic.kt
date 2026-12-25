package ru.ozero.desktop.engines.urnetwork

import java.util.Locale

internal enum class UrnetworkAuthAction { CHALLENGE, LOGIN, CREATE, CLIENT }
internal enum class UrnetworkAuthCategory { TIMEOUT, DNS, TLS, UNAVAILABLE, HTTP, REJECTED, INVALID_RESPONSE }

/** Only fixed categories and a numeric HTTP status may leave the SDK error boundary. */
internal data class UrnetworkAuthDiagnostic(
    val action: UrnetworkAuthAction,
    val category: UrnetworkAuthCategory,
    val httpStatus: Int? = null,
) {
    fun safeMessage(): String = buildString {
        append("URnetwork auth: action=")
        append(action.name.lowercase(Locale.ROOT))
        append(" category=")
        append(category.name.lowercase(Locale.ROOT))
        if (httpStatus != null) append(" status=$httpStatus")
    }
}

internal fun classifyUrnetworkAuthFailure(action: UrnetworkAuthAction, details: String?): UrnetworkAuthDiagnostic {
    val text = details.orEmpty().lowercase(Locale.ROOT)
    val status = HTTP_STATUS.find(text)?.groupValues?.get(1)?.toIntOrNull()
    val category = when {
        status != null -> UrnetworkAuthCategory.HTTP
        "timeout" in text || "timed out" in text || "deadline exceeded" in text -> UrnetworkAuthCategory.TIMEOUT
        "dns" in text || "no such host" in text || "name resolution" in text -> UrnetworkAuthCategory.DNS
        "tls" in text || "x509" in text || "certificate" in text -> UrnetworkAuthCategory.TLS
        else -> UrnetworkAuthCategory.UNAVAILABLE
    }
    return UrnetworkAuthDiagnostic(action, category, status)
}

private val HTTP_STATUS = Regex("^(?:http(?:/\\S+)?[ :]+)?([1-5][0-9]{2})(?:\\s|$)")
