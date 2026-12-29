package ru.ozero.app.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import ru.ozero.singboxfmt.BuiltinSubscriptionPolicy
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SingboxPresetSeedHistoryTest {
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
