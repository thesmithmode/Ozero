package ru.ozero.app.settings

import kotlinx.coroutines.flow.Flow
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.SettingsModel

interface ByeDpiEditorSettingsRepository {
    val settings: Flow<SettingsModel>

    data class Update(
        val args: String?,
        val defaultAccepted: Boolean? = null,
        val dnsServers: List<String>? = null,
        val useUiMode: Boolean? = null,
        val uiSettings: ByeDpiUiSettings? = null,
    )

    suspend fun updateByeDpiEditorSettings(update: Update)
}
