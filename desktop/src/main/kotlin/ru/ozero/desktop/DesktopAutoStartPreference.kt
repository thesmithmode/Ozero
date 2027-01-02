package ru.ozero.desktop

import ru.ozero.desktop.settings.DesktopAutoStartDisableReceipt
import ru.ozero.desktop.settings.DesktopAutoStartManager
import ru.ozero.desktop.settings.DesktopLoginChange
import ru.ozero.desktop.settings.DesktopPreferenceChanges
import ru.ozero.desktop.settings.PendingXdgDisableResult
import ru.ozero.desktop.settings.captureXdgDisableReceipt
import ru.ozero.desktop.settings.enableVerified
import ru.ozero.desktop.settings.finishPendingXdgDisable
import ru.ozero.desktop.settings.retirePendingXdgDisable
import ru.ozero.desktop.settings.rollbackLogin

internal fun DesktopAppState.updateAutoStartPreference(enabled: Boolean) {
    if (preferenceGenerationBlocked) return
    runCatching {
        val registrationChanges = if (enabled) {
            !autoStartManager.isRegisteredForCurrentLauncher()
        } else {
            autoStartManager.isEnabled()
        }
        val receipt = if (!enabled && registrationChanges) autoStartManager.captureXdgDisableReceipt() else null
        val saved = DesktopPreferenceChanges.write {
            val before = preferencesStore.snapshot()
            try {
                val login = DesktopLoginChange(receipt) {
                    if (registrationChanges) changeLoginRegistration(enabled, before, receipt)
                }
                preferencesStore.saveChange(userPreferences, login) { it.copy(autoConnect = enabled) }
            } finally {
                before?.fill(0)
            }
        }
        // The entry is already removed; a receipt cleanup error must not roll the preference back.
        val cleanupFailure = receipt?.let { pending ->
            runCatching { autoStartManager.finishPendingXdgDisable(preferencesStore, pending) }.exceptionOrNull()
        }
        saved to cleanupFailure
    }.onSuccess { (saved, cleanupFailure) ->
        applySavedPreferences(saved)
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
    var written: ByteArray? = null
    try {
        written = preferencesStore.snapshot()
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
            preferencesStore.rollbackLogin(before, written)
        } catch (rollback: Exception) {
            failure.addSuppressed(rollback)
            throw java.io.IOException(LOGIN_ROLLBACK_FAILED, failure)
        }
        throw failure
    } finally {
        written?.fill(0)
    }
}
