package ru.ozero.app.settings

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import ru.ozero.enginescore.settings.LegacyEngineMigration
import ru.ozero.enginescore.settings.SettingsKeys

internal object LegacyEnginePreferencesMigration : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val priority = currentData[SettingsKeys.ENGINE_AUTO_PRIORITY]
        return LegacyEngineMigration.isRemoved(currentData[SettingsKeys.MANUAL_ENGINE]) ||
            (priority != null && LegacyEngineMigration.cleanPriority(priority) != priority)
    }

    override suspend fun migrate(currentData: Preferences): Preferences {
        val result = currentData.toMutablePreferences()
        val manual = currentData[SettingsKeys.MANUAL_ENGINE]
        val priority = currentData[SettingsKeys.ENGINE_AUTO_PRIORITY]
        if (LegacyEngineMigration.removedSelection(manual, priority)) {
            result.remove(SettingsKeys.MANUAL_ENGINE)
            result[SettingsKeys.AUTO_START] = false
        }
        if (priority != null) {
            val cleaned = LegacyEngineMigration.cleanPriority(priority)
            if (cleaned == null) {
                result.remove(SettingsKeys.ENGINE_AUTO_PRIORITY)
            } else {
                result[SettingsKeys.ENGINE_AUTO_PRIORITY] = cleaned
            }
        }
        return result
    }

    override suspend fun cleanUp() = Unit
}
