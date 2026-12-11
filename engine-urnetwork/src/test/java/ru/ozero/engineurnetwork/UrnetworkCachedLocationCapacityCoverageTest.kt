package ru.ozero.engineurnetwork

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class UrnetworkCachedLocationCapacityCoverageTest {

    @Test
    fun `legacy JSON cache is capped at five hundred locations`() = runTest {
        val dataStore = FakePreferencesDataStore()
        val rows = (1..501).joinToString(",") { index ->
            "{\"name\":\"City $index\",\"code\":\"us\"}"
        }
        dataStore.edit { preferences ->
            preferences[stringPreferencesKey("urnetwork_cached_cities")] = "[$rows]"
        }

        val cities = DataStoreUrnetworkConfigStore(dataStore).config().first().cachedCities

        assertEquals(500, cities.size)
        assertEquals("City 1", cities.first().name)
        assertEquals("City 500", cities.last().name)
    }

    @Test
    fun `writing cached locations keeps only the configured maximum`() = runTest {
        val dataStore = FakePreferencesDataStore()
        val locations = (1..501).map { index ->
            UrnetworkCachedLocation(name = "City $index", countryCode = "US")
        }
        val store = DataStoreUrnetworkConfigStore(dataStore)

        store.update { it.copy(cachedCities = locations) }

        val cities = store.config().first().cachedCities
        assertEquals(500, cities.size)
        assertEquals("City 1", cities.first().name)
        assertEquals("City 500", cities.last().name)
    }

    private class FakePreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> get() = state

        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            return transform(state.value).also { state.value = it }
        }
    }
}
