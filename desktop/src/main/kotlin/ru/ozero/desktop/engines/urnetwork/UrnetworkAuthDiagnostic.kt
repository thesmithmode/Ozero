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

internal fun safeUrnetworkAuthMessage(message: String?): String? {
    val match = SAFE_AUTH_MESSAGE.matchEntire(message ?: return null) ?: return null
    val action = UrnetworkAuthAction.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == match.groupValues[1] }
        ?: return null
    val category = UrnetworkAuthCategory.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == match.groupValues[2] }
        ?: return null
    val statusText = match.groupValues[3]
    val status = if (statusText.isEmpty()) null else statusText.toIntOrNull() ?: return null
    if (status != null && (category != UrnetworkAuthCategory.HTTP || status !in 100..599)) return null
    return UrnetworkAuthDiagnostic(action, category, status).safeMessage().takeIf { it == message }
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
private val SAFE_AUTH_MESSAGE = Regex("URnetwork auth: action=([a-z_]+) category=([a-z_]+)(?: status=([0-9]{3}))?")
