package ru.ozero.app.di

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.singboxroom.dao.RestoreCommitDao

/** Room owns the commit decision. DataStore runs this before exposing any value after a process restart. */
internal class SingboxRestoreRecovery(private val commits: RestoreCommitDao) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean = currentData[TOKEN] != null

    override suspend fun migrate(currentData: Preferences): Preferences {
        val token = currentData[TOKEN] ?: return currentData
        val committed = commits.latest() == token
        return currentData.toMutablePreferences().apply { finish(this, token, committed) }
    }

    override suspend fun cleanUp() = Unit

    companion object {
        private val TOKEN = stringPreferencesKey("restore.pending.token")
        private val OLD_ID = longPreferencesKey("restore.pending.old.id")
        private val OLD_BLOB = byteArrayPreferencesKey("restore.pending.old.bean")
        private val NEW_ID = longPreferencesKey("restore.pending.new.id")
        private val NEW_BLOB = byteArrayPreferencesKey("restore.pending.new.bean")

        fun stage(values: MutablePreferences, token: String, next: RestoredSelection) {
            RestoredSelection.read(values).write(values, OLD_ID, OLD_BLOB)
            next.write(values, NEW_ID, NEW_BLOB)
            next.write(values)
            values[TOKEN] = token
        }

        fun finish(values: MutablePreferences, token: String, committed: Boolean) {
            if (values[TOKEN] != token) return
            if (!committed && RestoredSelection.read(values, NEW_ID, NEW_BLOB).matches(values)) {
                RestoredSelection.read(values, OLD_ID, OLD_BLOB).write(values)
            }
            values.remove(TOKEN)
            values.remove(OLD_ID)
            values.remove(OLD_BLOB)
            values.remove(NEW_ID)
            values.remove(NEW_BLOB)
        }
    }
}

internal class RestoredSelection(private val id: Long?, private val blob: ByteArray?) {
    fun matches(values: Preferences): Boolean =
        id == values[SingboxProbeService.SELECTED_PROFILE_KEY] &&
            blob.contentEquals(values[SingboxProbeService.BEAN_KEY])

    fun write(
        values: MutablePreferences,
        idKey: Preferences.Key<Long> = SingboxProbeService.SELECTED_PROFILE_KEY,
        blobKey: Preferences.Key<ByteArray> = SingboxProbeService.BEAN_KEY,
    ) {
        if (id == null) values.remove(idKey) else values[idKey] = id
        if (blob == null) values.remove(blobKey) else values[blobKey] = blob
    }

    companion object {
        fun read(
            values: Preferences,
            idKey: Preferences.Key<Long> = SingboxProbeService.SELECTED_PROFILE_KEY,
            blobKey: Preferences.Key<ByteArray> = SingboxProbeService.BEAN_KEY,
        ): RestoredSelection = RestoredSelection(values[idKey], values[blobKey])
    }
}
