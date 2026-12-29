package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopAutoStartDisableReceipt
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.PendingXdgDisableResult
import ru.ozero.desktop.settings.captureXdgDisableReceipt
import ru.ozero.desktop.settings.enableVerified
import ru.ozero.desktop.settings.finishPendingXdgDisable
import ru.ozero.desktop.settings.retirePendingXdgDisable

internal fun DesktopAppState.updateAutoStartPreference(enabled: Boolean) {
    if (preferenceGenerationBlocked) return
    val updated = userPreferences.copy(autoConnect = enabled)
    runCatching {
        val registrationChanges = if (enabled) {
            !autoStartManager.isRegisteredForCurrentLauncher()
        } else {
            autoStartManager.isEnabled()
        }
        val receipt = if (!enabled && registrationChanges) autoStartManager.captureXdgDisableReceipt() else null
        val before = preferencesStore.snapshot()
        try {
            // The false preference and pending Linux receipt must be one atomic write.
            if (receipt == null) {
                preferencesStore.save(updated)
            } else {
                preferencesStore.save(updated, onboardingPending = false, pendingDisable = receipt)
            }
            if (registrationChanges) changeLoginRegistration(enabled, before, receipt)
        } finally {
            before?.fill(0)
        }
        // The entry is already removed; a receipt cleanup error must not roll the preference back.
        receipt?.let { pending ->
            runCatching { autoStartManager.finishPendingXdgDisable(preferencesStore, pending) }.exceptionOrNull()
        }
    }.onSuccess { cleanupFailure ->
        userPreferences = updated
        // Re-enabling the preference schedules the next login, not the previously cancelled one.
        if (!enabled) autoConnectStartupHandled = true
        if (cleanupFailure == null) autoStartError = null else autoStartErrorMessage.setResource("desktop_login_retry")
    }.onFailure { failure ->
        autoStartErrorMessage.setResource(loginMessageKey(failure.message, "desktop_login_save"))
    }
}

private fun DesktopAppState.changeLoginRegistration(
    enabled: Boolean,
    before: ByteArray?,
    receipt: DesktopAutoStartDisableReceipt?,
) {
    try {
        when {
            enabled -> autoStartManager.enableVerified()
            receipt == null -> autoStartManager.disable()
            else -> {
                preferencesStore.pendingAutoStartDisable.confirmDurable(receipt)
                if (autoStartManager.retirePendingXdgDisable(receipt) == PendingXdgDisableResult.CHANGED) {
                    throw java.io.IOException(DesktopAutoStartManager.ENTRY_CHANGED)
                }
            }
        }
    } catch (failure: Exception) {
        try {
            preferencesStore.restoreSnapshot(before)
        } catch (rollback: Exception) {
            failure.addSuppressed(rollback)
            throw java.io.IOException(LOGIN_ROLLBACK_FAILED, failure)
        }
        throw failure
    }
}
