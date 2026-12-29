package ru.ozero.desktop.settings

import ru.ozero.desktop.engines.fptn.isValidDesktopFptnSniDomain

data class FptnSniEditorUiState(
    val saved: String,
    val draft: String,
    val error: String?,
)

data class FptnSniEditorUiActions(
    val onChange: (String) -> Unit,
    val onSave: () -> Unit,
    val onReset: () -> Unit,
)

data class FptnSniSaveResult(
    val preferences: DesktopUserPreferences? = null,
    val error: FptnSniSaveError? = null,
)

enum class FptnSniSaveError { INVALID, SAVE }

/** Validates and atomically persists the operator's nonsecret FPTN SNI setting. */
internal object DesktopFptnSniSettings {
    fun restoredEditorState(preferences: DesktopUserPreferences): FptnSniEditorUiState =
        FptnSniEditorUiState(
            saved = preferences.fptnSniDomain,
            draft = preferences.fptnSniDomain,
            error = null,
        )

    fun validate(candidate: String): String? = candidate.trim().takeIf(::isValidDesktopFptnSniDomain)

    fun save(
        store: DesktopPreferencesStore,
        current: DesktopUserPreferences,
        candidate: String,
    ): FptnSniSaveResult {
        val domain = validate(candidate)
            ?: return FptnSniSaveResult(error = FptnSniSaveError.INVALID)
        val updated = current.copy(fptnSniDomain = domain)
        return try {
            store.save(updated)
            FptnSniSaveResult(preferences = updated)
        } catch (_: Exception) {
            FptnSniSaveResult(error = FptnSniSaveError.SAVE)
        }
    }
}
