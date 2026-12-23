package ru.ozero.app.settings

import android.content.SharedPreferences
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import ru.ozero.app.BootReceiver
import ru.ozero.enginescore.settings.SettingsKeys

internal class LegacyAutoStartPreferencesMigration(
    private val legacy: SharedPreferences,
) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean =
        currentData[SettingsKeys.AUTO_START] == null && legacy.contains(BootReceiver.KEY_AUTO_START)

    override suspend fun migrate(currentData: Preferences): Preferences {
        if (!shouldMigrate(currentData)) return currentData
        return currentData.toMutablePreferences().apply {
            this[SettingsKeys.AUTO_START] = legacy.getBoolean(BootReceiver.KEY_AUTO_START, false)
        }
    }

    override suspend fun cleanUp() = Unit
}
