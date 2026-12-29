package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.first
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxsubscription.PresetSeedHistory

internal class SingboxPresetSeedHistory(
    private val store: DataStore<Preferences>,
    private val trustedCatalog: () -> List<String>,
) : PresetSeedHistory {
    private val trustedKeys: Map<String, String> by lazy {
        val catalog = trustedCatalog()
        catalog.mapNotNull { url -> BuiltinSubscriptionPolicy.key(url, catalog)?.let { url.trim() to it } }.toMap()
    }

    override fun keyFor(url: String): String? = if (url.isBlank()) null else trustedKeys[url.trim()]

    override suspend fun keys(): Set<String> = store.data.first()[KEY].orEmpty()

    override suspend fun remember(key: String) {
        require(key in trustedKeys.values)
        store.edit { preferences -> preferences[KEY] = preferences[KEY].orEmpty() + key }
    }

    private companion object {
        val KEY = stringSetPreferencesKey("builtin_subscription_seed_history")
    }
}
