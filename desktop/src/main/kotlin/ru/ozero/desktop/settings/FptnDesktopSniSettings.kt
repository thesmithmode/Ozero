package ru.ozero.desktop.settings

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
    val error: String? = null,
)

/** Validates and atomically persists the operator's nonsecret FPTN SNI setting. */
internal object DesktopFptnSniSettings {
    private const val MAX_DOMAIN_LENGTH = 253
    private val labelPattern = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")

    fun restoredEditorState(preferences: DesktopUserPreferences): FptnSniEditorUiState =
        FptnSniEditorUiState(
            saved = preferences.fptnSniDomain,
            draft = preferences.fptnSniDomain,
            error = null,
        )

    fun validate(candidate: String): String? {
        val domain = candidate.trim()
        if (domain.isEmpty() || domain.length > MAX_DOMAIN_LENGTH) return null
        return domain.takeIf { value -> value.split('.').all { label -> labelPattern.matches(label) } }
    }

    fun save(
        store: DesktopPreferencesStore,
        current: DesktopUserPreferences,
        candidate: String,
    ): FptnSniSaveResult {
        val domain = validate(candidate)
            ?: return FptnSniSaveResult(error = "Укажите корректный домен SNI.")
        val updated = current.copy(fptnSniDomain = domain)
        return try {
            store.save(updated)
            FptnSniSaveResult(preferences = updated)
        } catch (_: Exception) {
            FptnSniSaveResult(error = "Не удалось сохранить домен SNI. Предыдущее значение сохранено.")
        }
    }
}
