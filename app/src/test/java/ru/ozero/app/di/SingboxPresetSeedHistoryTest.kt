package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import org.json.JSONObject
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import ru.ozero.singboxfmt.BuiltinSubscriptionIdentity
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SingboxPresetSeedHistoryTest {
    @Test
    fun `all bundled legacy hashes resolve to distinct provider scoped identities`() = runBlocking {
        val groups = JSONObject(File("src/main/assets/singbox/preset_groups.json").readText()).getJSONArray("groups")
        val presets = (0 until groups.length()).map { index ->
            val group = groups.getJSONObject(index)
            BuiltinSubscriptionIdentity.Preset(
                group.getString("provider"), group.getString("id"), group.getString("url"),
            )
        }
        val store = MemoryStore()
        val hashes = presets.map { requireNotNull(BuiltinSubscriptionPolicy.key(it.url, listOf(it.url))) }.toSet()
        store.edit { it[stringSetPreferencesKey("builtin_subscription_seed_history")] = hashes }
        val history = SingboxPresetSeedHistory(store, { presets }) { presets.map { it.url } }
        assertEquals(9, presets.size)
        assertEquals(presets.map { it.key }.toSet(), history.keys())
        assertEquals(9, history.keys().size)
    }

    @Test
    fun `old url hash is read as provider scoped identity`() = runBlocking {
        val url = "https://public.example/sub"
        val preset = BuiltinSubscriptionIdentity.Preset("singbox", "one", url)
        val store = MemoryStore()
        val old = requireNotNull(BuiltinSubscriptionPolicy.key(url, listOf(url)))
        store.edit { it[stringSetPreferencesKey("builtin_subscription_seed_history")] = setOf(old) }
        val history = SingboxPresetSeedHistory(store, { listOf(preset) }) { listOf(url) }
        assertEquals(setOf(preset.key), history.keys())
        assertEquals(preset.key, history.keyFor(url))
        assertEquals(
            setOf(preset.key),
            store.data.first()[stringSetPreferencesKey("builtin_subscription_seed_history")],
        )
    }

    @Test
    fun `bundled parser accepts previous urls and history keeps deletion after a mirror change`() = runBlocking {
        val old = "https://old.example/sub"
        val current = "https://new.example/sub"
        val groups = parseBundledSingboxGroups(
            """{"groups":[{"name":"Name","provider":"singbox","id":"one","url":"$current","previousUrls":["$old"]}]}""",
        )
        val group = groups.single()
        val identity = BuiltinSubscriptionIdentity.Preset(group.provider, group.id, group.url, group.previousUrls)
        val store = MemoryStore()
        val hash = requireNotNull(BuiltinSubscriptionPolicy.key(old, listOf(old)))
        store.edit { it[stringSetPreferencesKey("builtin_subscription_seed_history")] = setOf(hash) }
        val history = SingboxPresetSeedHistory(store, { listOf(identity) }) { listOf(current) }
        assertEquals(setOf(identity.key), history.keys())
        assertEquals(identity.key, history.keyFor(old))
        assertEquals(
            setOf(identity.key),
            store.data.first()[stringSetPreferencesKey("builtin_subscription_seed_history")],
        )
        val later = SingboxPresetSeedHistory(
            store,
            { listOf(identity.copy(previousUrls = emptyList())) },
        ) { listOf(current) }
        assertEquals(setOf(identity.key), later.keys())
    }

    @Test
    fun `trusted catalog is loaded once for multiple records`() = runBlocking {
        val catalog = listOf("https://first.example/sub", "https://second.example/sub")
        var reads = 0
        val history = SingboxPresetSeedHistory(MemoryStore()) {
            reads++
            catalog
        }
        history.remember(requireNotNull(BuiltinSubscriptionPolicy.key(catalog[0], catalog)))
        history.remember(requireNotNull(BuiltinSubscriptionPolicy.key(catalog[1], catalog)))
        assertEquals(1, reads)
    }

    @Test
    fun `only trusted preset hashes are persisted`() = runBlocking {
        val url = "https://public.example/sub"
        val other = "https://private.example/sub"
        val catalog = listOf(url)
        val store = MemoryStore()
        val history = SingboxPresetSeedHistory(store) { catalog }
        val trusted = requireNotNull(BuiltinSubscriptionPolicy.key(url, catalog))
        val untrusted = requireNotNull(BuiltinSubscriptionPolicy.key(other, listOf(other)))

        assertEquals(trusted, history.keyFor(url))
        assertEquals(null, history.keyFor(other))
        history.remember(trusted)
        assertFailsWith<IllegalArgumentException> { history.remember(untrusted) }
        assertEquals(setOf(trusted), history.keys())
        assertFalse(store.data.first().toString().contains(url))
        assertFalse(store.data.first().toString().contains(other))
    }

    private class MemoryStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> get() = state
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            state.value = transform(state.value)
            return state.value
        }
    }
}
