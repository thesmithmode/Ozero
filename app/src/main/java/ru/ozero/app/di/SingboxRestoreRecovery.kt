package ru.ozero.app.di

import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import ru.ozero.app.ui.settings.engines.singbox.SingboxProbeService
import ru.ozero.singboxroom.dao.RestoreCommitDao
import ru.ozero.enginesingbox.SINGBOX_AUTO_GROUP_KEY
import ru.ozero.enginesingbox.SINGBOX_PINNED_PROFILE_KEY
import ru.ozero.enginesingbox.SINGBOX_PIN_IDENTITY_KEY
import ru.ozero.enginesingbox.singboxExcludedCountriesKey
import org.json.JSONObject
import org.json.JSONArray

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
        private val OLD_POLICY = stringPreferencesKey("restore.pending.old.policy")
        private val NEW_POLICY = stringPreferencesKey("restore.pending.new.policy")

        fun stage(
            values: MutablePreferences,
            token: String,
            next: RestoredSelection,
            policy: RestoredAutoPolicy? = null,
        ) {
            RestoredSelection.read(values).write(values, OLD_ID, OLD_BLOB)
            next.write(values, NEW_ID, NEW_BLOB)
            next.write(values)
            if (policy != null) {
                values[OLD_POLICY] = RestoredAutoPolicy.read(values).encode()
                values[NEW_POLICY] = policy.encode()
                policy.write(values)
            }
            values[TOKEN] = token
        }

        fun finish(values: MutablePreferences, token: String, committed: Boolean) {
            if (values[TOKEN] != token) return
            if (!committed && RestoredSelection.read(values, NEW_ID, NEW_BLOB).matches(values)) {
                RestoredSelection.read(values, OLD_ID, OLD_BLOB).write(values)
            }
            if (!committed) {
                val old = values[OLD_POLICY]?.let(RestoredAutoPolicy::decode)
                val new = values[NEW_POLICY]?.let(RestoredAutoPolicy::decode)
                if (old != null && new != null && RestoredAutoPolicy.read(values) == new) old.write(values)
            }
            values.remove(OLD_POLICY)
            values.remove(NEW_POLICY)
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

internal data class RestoredAutoPolicy(
    val group: Long?,
    val pinned: Long?,
    val excluded: Map<Long, Set<String>>,
    val pinIdentity: String? = null,
) {
    fun write(values: MutablePreferences) {
        values.asMap().keys.filter { it.name.startsWith(PREFIX) }.forEach { values.remove(it) }
        if (group == null) values.remove(SINGBOX_AUTO_GROUP_KEY) else values[SINGBOX_AUTO_GROUP_KEY] = group
        if (pinned == null) values.remove(SINGBOX_PINNED_PROFILE_KEY) else values[SINGBOX_PINNED_PROFILE_KEY] = pinned
        if (pinIdentity == null) {
            values.remove(SINGBOX_PIN_IDENTITY_KEY)
        } else {
            values[SINGBOX_PIN_IDENTITY_KEY] = pinIdentity
        }
        excluded.forEach { (id, countries) -> values[singboxExcludedCountriesKey(id)] = countries }
    }
    fun encode(): String {
        val root = JSONObject()
        group?.let { root.put("group", it) }
        pinned?.let { root.put("pinned", it) }
        pinIdentity?.let { root.put("pinIdentity", it) }
        val items = JSONObject()
        excluded.forEach { (id, countries) -> items.put(id.toString(), JSONArray(countries.sorted())) }
        root.put("excluded", items)
        return root.toString()
    }
    companion object {
        private const val PREFIX = "singbox_auto_excluded_countries_"
        fun read(values: Preferences): RestoredAutoPolicy {
            val excluded = values.asMap().entries.mapNotNull { (key, value) ->
                val id = key.name.removePrefix(PREFIX).takeIf { key.name.startsWith(PREFIX) }?.toLongOrNull()
                @Suppress("UNCHECKED_CAST")
                if (id == null || value !is Set<*>) null else id to (value as Set<String>)
            }.toMap()
            return RestoredAutoPolicy(
                values[SINGBOX_AUTO_GROUP_KEY],
                values[SINGBOX_PINNED_PROFILE_KEY],
                excluded,
                values[SINGBOX_PIN_IDENTITY_KEY],
            )
        }
        fun decode(text: String): RestoredAutoPolicy {
            val root = JSONObject(text)
            val obj = root.getJSONObject("excluded")
            val excluded = obj.keys().asSequence().associate { key ->
                val arr = obj.getJSONArray(key)
                key.toLong() to (0 until arr.length()).map { arr.getString(it) }.toSet()
            }
            return RestoredAutoPolicy(
                if (root.has("group")) root.getLong("group") else null,
                if (root.has("pinned")) root.getLong("pinned") else null,
                excluded,
                if (root.has("pinIdentity")) root.getString("pinIdentity") else null,
            )
        }
    }
}
