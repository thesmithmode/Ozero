package ru.ozero.engineurnetwork

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.mutablePreferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UrnetworkLocationStorageEdgeTest {
    private val source = object : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences {
            val result = transform(data.value)
            data.value = result
            return result
        }
    }
    private val store = DataStoreUrnetworkConfigStore(source)

    @Test
    fun `blank preference fields clear previously selected locations independently`() = runTest {
        val chosen = UrnetworkLocationSelection(" fr ", " Occitanie ", " Toulouse ")
        val normalized = UrnetworkLocationSelection("FR", "Occitanie", "Toulouse")
        for (target in listOf(store, InMemoryUrnetworkConfigStore())) {
            target.setSelectedLocation(chosen)
            assertEquals(normalized, target.selectedLocation().first())
            val city = chosen.copy(region = "  ")
            target.setSelectedLocation(city)
            assertEquals(normalized.copy(region = null), target.selectedLocation().first())
            assertEquals(normalized.copy(region = null), city.normalized())
            val region = chosen.copy(countryCode = " ", city = "\t")
            target.setSelectedLocation(region)
            assertEquals(UrnetworkLocationSelection(null, "Occitanie", null), target.selectedLocation().first())
            assertEquals(region.normalized(), target.selectedLocation().first())
            target.setSelectedLocation(UrnetworkLocationSelection(" ", "\t", "  "))
            assertEquals(UrnetworkLocationSelection.EMPTY, target.selectedLocation().first())
            assertNull(target.selectedLocation().first().normalized())
        }
    }

    @Test
    fun `legacy updates after initial migration never expose blank credentials`() = runTest {
        val history = mutableListOf<UrnetworkConfig>()
        val observer = launch { store.config().take(2).toList(history) }
        testScheduler.runCurrent()
        assertEquals(1, history.size)
        source.data.value = mutablePreferencesOf(
            stringPreferencesKey("urnetwork_by_jwt") to "legacy",
            stringPreferencesKey("urnetwork_by_client_jwt") to "   ",
            stringPreferencesKey("urnetwork_cached_cities") to "  \tFR\nToulouse\tfr\tOccitanie",
        )
        observer.join()
        assertEquals("legacy", history.last().byJwt)
        assertNull(history.last().byClientJwt)
        val city = history.last().cachedCities.single()
        assertEquals("Toulouse", city.name)
        assertEquals("FR", city.countryCode)
    }

    @Test
    fun `failed update keeps all four location lists and current selection intact`() = runTest {
        val paris = UrnetworkCachedLocation("Paris", "fr", city = "Paris")
        val invalid = UrnetworkCachedLocation("Unknown", null)
        val rows = listOf(invalid, paris)
        store.setCachedLocations(rows, rows, rows, rows)
        val selected = UrnetworkLocationSelection("FR", null, "Paris")
        store.setSelectedLocation(selected)
        val error = assertFailsWith<IOException> {
            store.update { throw IOException("reload interrupted") }
        }
        assertEquals("reload interrupted", error.message)
        val snapshot = store.config().first()
        assertEquals(selected, snapshot.selectedLocation)
        val lists = listOf(
            snapshot.cachedCountries,
            snapshot.cachedRegions,
            snapshot.cachedCities,
            snapshot.cachedBestMatches,
        )
        assertTrue(lists.all { it == listOf(paris.copy(countryCode = "FR")) })
    }
}
