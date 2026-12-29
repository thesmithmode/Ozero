package ru.ozero.desktop

import java.util.concurrent.CompletionException
import java.util.concurrent.ExecutionException
import kotlinx.coroutines.CancellationException
import ru.ozero.desktop.settings.DesktopLogStore
import ru.ozero.desktop.settings.DesktopStrings
import ru.ozero.desktop.vpn.core.DesktopAutoConnectCoordinator
import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal tailrec fun isStartCancellation(failure: Throwable?): Boolean = when (failure) {
    is CompletionException, is ExecutionException -> isStartCancellation(failure.cause)
    else -> failure is CancellationException
}

internal fun handoverErrorResource(message: String): String? = when (message) {
    "Не удалось запустить выбранный движок." -> "dialog_handover_engine_failed"
    "Не удалось повторить подключение." -> "dialog_handover_retry_failed"
    "Подключение отменено." -> "dialog_handover_cancelled"
    else -> null
}

internal fun engineStartError(
    result: DesktopEngineStartOutcome?,
    failure: Throwable?,
    fallback: String,
    exceptionFallback: String = fallback,
    rejected: String = fallback,
    cancelled: String? = null,
): String? {
    val message = if (failure != null) {
        if (isStartCancellation(failure)) cancelled else failure.message ?: exceptionFallback
    } else {
        when (result) {
            DesktopEngineStartOutcome.Started -> null
            DesktopEngineStartOutcome.Cancelled -> cancelled
            DesktopEngineStartOutcome.Rejected -> rejected
            is DesktopEngineStartOutcome.Failed -> result.message
            null -> fallback
        }
    }
    return message?.let(::safeEngineStartMessage)?.ifBlank { fallback }
}

private fun safeEngineStartMessage(message: String): String {
    val withoutUrls = message.replace(Regex("(?i)\\b[a-z][a-z0-9+.-]*://[^\\s\"']+"), "<redacted-url>")
    return DesktopLogStore.sanitizeForDisplay(withoutUrls)
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(300)
}

/** Keep the diagnostic stage independent of the selected display language. */
internal fun startupLogMessage(result: DesktopAutoConnectCoordinator.Result?, fallback: String): String =
    when (result) {
        is DesktopAutoConnectCoordinator.Result.Exhausted -> DesktopStrings.get(
            "desktop_start_exhausted", "ru", DesktopLogStore.sanitizeNetworkOutput(result.lastFailure),
        )
        is DesktopAutoConnectCoordinator.Result.Blocked -> DesktopLogStore.sanitizeNetworkOutput(result.message)
        else -> fallback
    }

internal fun autoConnectFeedback(
    result: DesktopAutoConnectCoordinator.Result?,
    failure: Throwable?,
    ipv4Only: Boolean = false,
): DesktopStartupNotice? = when {
    failure != null -> DesktopStartupNotice.resource("desktop_start_unsafe")
    result is DesktopAutoConnectCoordinator.Result.Connected ->
        if (ipv4Only) DesktopStartupNotice.resource("desktop_start_ipv4") else null
    result == DesktopAutoConnectCoordinator.Result.Cancelled -> null
    result is DesktopAutoConnectCoordinator.Result.Exhausted ->
        DesktopStartupNotice.reason(result.lastFailure, exhausted = true)
    result is DesktopAutoConnectCoordinator.Result.Blocked ->
        DesktopStartupNotice.reason(result.message, fallback = "desktop_start_unsafe")
    result == DesktopAutoConnectCoordinator.Result.AlreadyRunning ->
        DesktopStartupNotice.resource("desktop_start_busy")
    else -> DesktopStartupNotice.resource("desktop_start_failed")
}

internal fun DesktopLocalizedMessageState.showEngineStartup(
    result: DesktopEngineStartOutcome?,
    failure: Throwable?,
    fallback: String,
    stopping: Boolean = false,
    capabilityReason: String? = null,
) {
    when {
        isStartCancellation(failure) -> value = null
        failure != null -> setResource(if (stopping) "desktop_start_previous" else fallback)
        result == DesktopEngineStartOutcome.Rejected -> setResource("desktop_start_switch")
        result is DesktopEngineStartOutcome.Failed -> {
            if (result.message == capabilityReason &&
                !DesktopStartupNotice.known(result.message) &&
                DesktopLogStore.sanitizeNetworkOutput(result.message) == result.message
            ) {
                value = capabilityReason
            } else {
                setStartup(DesktopStartupNotice.reason(result.message, fallback))
            }
        }
        result == null -> setResource(fallback)
        else -> value = null
    }
}
