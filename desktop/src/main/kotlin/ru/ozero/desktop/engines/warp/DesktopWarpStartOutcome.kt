package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome

internal fun warpStartupFailureOutcome(
    cleanupComplete: Boolean,
    safeError: String?,
): DesktopEngineStartOutcome.Failed =
    DesktopEngineStartOutcome.Failed(
        cleanupComplete = cleanupComplete,
        message = safeError?.takeIf(String::isNotBlank) ?: if (cleanupComplete) {
            "Не удалось запустить WARP."
        } else {
            "Не удалось полностью очистить WARP-сеанс. " +
                "Нажмите «Отключить» повторно."
        },
    )
