package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.linux.linuxHelperFailureDetails

internal fun warpStartupFailureOutcome(
    cleanupComplete: Boolean,
    safeError: String?,
    failure: Throwable? = null,
): DesktopEngineStartOutcome.Failed {
    val details = linuxHelperFailureDetails(failure)
    return DesktopEngineStartOutcome.Failed(
        errorCode = details?.errorCode,
        conflictInterface = details?.conflictInterface,
        conflictOwner = details?.conflictOwner,
        handoverManager = details?.handoverManager,
        cleanupComplete = cleanupComplete,
        message = safeError?.takeIf(String::isNotBlank) ?: if (cleanupComplete) {
            "Не удалось запустить WARP."
        } else {
            "Не удалось полностью очистить WARP-сеанс. " +
                "Нажмите «Отключить» повторно."
        },
    )
}
