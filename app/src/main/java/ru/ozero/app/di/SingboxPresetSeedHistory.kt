package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import ru.ozero.singboxsubscription.PresetSeedHistory

internal class SingboxPresetSeedHistory(
    private val store: DataStore<Preferences>,
    private val identities: () -> List<BuiltinSubscriptionIdentity.Preset> = { emptyList() },
    private val trustedCatalog: () -> List<String>,
) : PresetSeedHistory {
    private val identityCatalog by lazy(identities)
    private val trustedKeys: Map<String, String> by lazy {
        val catalog = trustedCatalog()
        catalog.mapNotNull { url ->
            val key = BuiltinSubscriptionIdentity.find(url, identityCatalog)?.key
                ?: BuiltinSubscriptionPolicy.key(url, catalog)
            key?.let { url.trim() to it }
        }.toMap()
    }

    override fun keyFor(url: String): String? = if (url.isBlank()) {
        null
    } else {
        BuiltinSubscriptionIdentity.find(url, identityCatalog)?.key ?: trustedKeys[url.trim()]
    }

    override suspend fun keys(): Set<String> {
        val preferences = store.edit { preferences ->
            val old = preferences[KEY].orEmpty()
            val migrated = BuiltinSubscriptionIdentity.migrate(old, identityCatalog)
            if (old != migrated) preferences[KEY] = migrated
        }
        return preferences[KEY].orEmpty()
    }

    override suspend fun remember(key: String) {
        require(key in trustedKeys.values)
        store.edit { preferences -> preferences[KEY] = preferences[KEY].orEmpty() + key }
    }

    private companion object {
        val KEY = stringSetPreferencesKey("builtin_subscription_seed_history")
    }
}
