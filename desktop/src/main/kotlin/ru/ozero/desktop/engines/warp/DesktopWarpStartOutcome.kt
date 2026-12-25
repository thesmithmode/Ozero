package ru.ozero.desktop.engines.warp

import ru.ozero.desktop.vpn.core.DesktopEngineStartOutcome
import ru.ozero.desktop.vpn.core.nativeStartupFailureOutcome

internal fun warpStartupFailureOutcome(
    cleanupComplete: Boolean,
    safeError: String?,
    failure: Throwable? = null,
): DesktopEngineStartOutcome.Failed =
    nativeStartupFailureOutcome("WARP", cleanupComplete, safeError, failure)
