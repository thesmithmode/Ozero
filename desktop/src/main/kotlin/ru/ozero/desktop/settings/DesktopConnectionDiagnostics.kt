package ru.ozero.desktop.settings

import org.json.JSONObject
import ru.ozero.desktop.DesktopDiagnosticText
import ru.ozero.desktop.DesktopUiText
import ru.ozero.desktop.engines.singbox.REALITY_VERIFICATION_FAILURE
import ru.ozero.desktop.vpn.linux.LinuxHelperBrokerException
import ru.ozero.desktop.vpn.linux.hasSafeErrorParams
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails
import ru.ozero.desktop.vpn.linux.linuxHelperFailureText

/** Shared production path for recording a failed connection and its sanitized stack details. */
object DesktopConnectionDiagnostics {
    private val operaToken = Regex("\\bopera\\b")
    private val singboxLocalExit = Regex(
        """sing-box (config rejected|exited during startup|process exited) \(exit (-?[0-9]{1,10})\)\.""",
    )

    fun sanitizeMessage(message: String?, fallback: String): String =
        message?.takeIf(DesktopUiText::isReasonMessage)
            ?: message?.takeIf(::isKnownFailureText)
            ?: message?.let(::localSingboxFailureText)
            ?: message
                ?.let(DesktopLogStore::sanitizeForDisplay)
                ?.take(2_048)
                ?.takeIf(String::isNotBlank)
                ?.let(::userFacingFailureText)
            ?: userFacingFailureText(fallback)

    fun sanitizeFailure(failure: Throwable?, fallback: String): String {
        val details = linuxHelperFailureDetails(failure)
        if (details != null) {
            if (details.errorCode == "DEPENDENCY_MISSING") {
                typedDependencyHint(failure)?.let { return it }
            }
            val params = JSONObject()
            details.conflictInterface?.let { params.put("interface", it) }
            details.conflictOwner?.let { params.put("owner", it) }
            details.residualRule?.let { params.put("family", it.family).put("priority", it.priority) }
            val safeParams = if (hasSafeErrorParams(details.errorCode, params)) params else JSONObject()
            return linuxHelperFailureText(details.errorCode, safeParams)
        }
        val visited = mutableSetOf<Throwable>()
        var current = failure
        while (current != null && visited.add(current)) {
            if (current is kotlinx.coroutines.CancellationException) return "Подключение отменено."
            current = current.cause
        }
        return sanitizeMessage(failure?.message, fallback)
    }

    /** Keep the compiled dependency hint from the same first typed helper cause, never raw stderr. */
    private fun typedDependencyHint(failure: Throwable?): String? {
        val visited = mutableSetOf<Throwable>()
        var current = failure
        while (current != null && visited.add(current)) {
            if (current is LinuxHelperBrokerException && current.errorCode != null) {
                return if (current.errorCode == "DEPENDENCY_MISSING") current.missingDependency?.installHint else null
            }
            current = current.cause
        }
        return null
    }

    private fun userFacingFailureText(value: String): String {
        if (isKnownFailureText(value)) return value
        val text = value.lowercase()
        return when {
            "route" in text && ("conflict" in text || "overlap" in text) ->
                "Обнаружен конфликт сетевых маршрутов. Отключите другой VPN и повторите подключение."
            "masque" in text -> "Не удалось запустить MASQUE. Подробности и причина ошибки доступны в журнале."
            "byedpi" in text || "hev" in text ->
                "Не удалось запустить ByeDPI. Проверьте журнал и убедитесь, что системные зависимости доступны."
            text == "sing-box exited unexpectedly; protected routes remain leased." ->
                "sing-box неожиданно завершил работу. Защищённые маршруты сохраняются до отключения."
            "sing-box" in text || "singbox" in text ->
                "Не удалось запустить sing-box. Подробности и причина ошибки доступны в журнале."
            "fptn" in text -> "Не удалось запустить FPTN. Подробности доступны в журнале."
            operaToken.containsMatchIn(text) ->
                "Не удалось запустить Opera. Подробности доступны в журнале."
            else -> systemFailureText(text)
        }
    }

    private fun systemFailureText(text: String): String =
        when {
            "dependency" in text || "unavailable" in text || "not installed" in text ->
                "Необходимый системный компонент недоступен. Установите его и повторите попытку."
            "timeout" in text || "timed out" in text ->
                "Время ожидания подключения истекло. Проверьте интернет-соединение и повторите попытку."
            "cancel" in text || "interrupt" in text -> "Подключение отменено."
            else -> "Не удалось выполнить операцию VPN. Подробности и причина ошибки доступны в журнале."
        }

    private fun isKnownFailureText(value: String): Boolean =
        value == "Ошибка сети" ||
            value == REALITY_VERIFICATION_FAILURE ||
            value in proxyFallbacks ||
            DesktopDiagnosticText.isKnown(value)

    private val proxyFallbacks = setOf(
        "Подключение на этой платформе недоступно.",
        "Параметры VPN-движка недопустимы.",
        "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа.",
        "Не удалось подключить VPN-движок. Проверьте конфигурацию и права доступа к TUN.",
    )

    /**
     * Only preserve the numeric status from the exact messages emitted by DesktopSingboxProcess.
     * Do not forward process output, arbitrary paths or launcher exception descriptions to the UI.
     */
    private fun localSingboxFailureText(value: String): String? {
        if (value == "sing-box validation timed out.") {
            return "Истекло время проверки конфигурации sing-box. Проверьте профиль и повторите попытку."
        }
        if (value == "sing-box did not become ready before startup timed out.") {
            return "sing-box не запустился за отведённое время. Подробности доступны в журнале."
        }
        val match = singboxLocalExit.matchEntire(value) ?: return null
        val rawCode = match.groupValues[2]
        val code = rawCode.toIntOrNull()?.takeIf { it.toString() == rawCode } ?: return null
        return when (match.groupValues[1]) {
            "config rejected" -> "sing-box отклонил конфигурацию (код завершения: $code). Проверьте профиль и журнал."
            "exited during startup" ->
                "sing-box завершил работу при запуске (код завершения: $code). Подробности в журнале."
            "process exited" -> "Процесс sing-box завершил работу (код завершения: $code). Подробности в журнале."
            else -> null
        }
    }

    @Throws(java.io.IOException::class)
    fun recordFailure(store: DesktopLogStore, component: String, message: String, failure: Throwable) {
        if (failure is kotlinx.coroutines.CancellationException) return
        store.appendFailure(component, message, failure)
    }
}
