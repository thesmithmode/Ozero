package ru.ozero.app.ui.settings.engines

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
internal class UrnetworkLocationSearchViewModelTest : UrnetworkLocationsViewModelFixture() {
    @Test
    fun `setSearchQuery trims input and filters cached locations and best matches`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedCountries = listOf(
                    UrnetworkCachedLocation(name = "Germany", countryCode = "DE"),
                    UrnetworkCachedLocation(name = "Poland", countryCode = "PL"),
                ),
                cachedBestMatches = listOf(
                    UrnetworkCachedLocation(name = "Germany Top", countryCode = "DE"),
                ),
            ),
        )
        val bridge = FakeUrnetworkBridge(deviceAvailable = false)
        val v = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, idleTunnel())
        advanceUntilIdle()

        v.setSearchQuery("  гер  ")
        advanceUntilIdle()

        val filtered = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertEquals(1, filtered.countries.size)
        assertEquals("DE", filtered.countries.single().countryCode)
        assertEquals(1, filtered.bestMatches.size)

        v.setSearchQuery("   ")
        advanceUntilIdle()

        val blank = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertTrue(blank.bestMatches.isEmpty())
    }

    @Test
    fun `config change preserves active query across cached catalogs and clearing restores all rows`() = runTest {
        val de = UrnetworkCachedLocation(name = "Germany", countryCode = "DE")
        val pl = UrnetworkCachedLocation(name = "Poland", countryCode = "PL")
        val catalog = listOf(de, pl)
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedCountries = catalog, cachedRegions = catalog, cachedCities = catalog, cachedBestMatches = catalog,
            ),
        )
        val v = vm(FakeUrnetworkBridge(deviceAvailable = false), store)
        advanceUntilIdle()
        v.setSearchQuery(" PL ")
        store.inject { it.copy(fixedIpSize = !it.fixedIpSize) }
        advanceUntilIdle()

        fun assertPolandOnly() {
            val state = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
            for (rows in listOf(state.countries, state.regions, state.cities, state.bestMatches)) {
                assertEquals(listOf("PL"), rows.map { it.countryCode })
            }
        }
        assertPolandOnly()
        v.refresh()
        assertIs<UrnetworkSettingsUiState.NotConnected>(v.uiState.value)
        v.setProvidePaused(true)
        assertPolandOnly()
        v.refresh()
        store.inject { it.copy(fixedIpSize = !it.fixedIpSize) }
        advanceUntilIdle()
        assertPolandOnly()
        v.setSearchQuery("")
        val all = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        for (rows in listOf(all.countries, all.regions, all.cities)) {
            assertEquals(listOf("DE", "PL"), rows.map { it.countryCode })
        }
        assertTrue(all.bestMatches.isEmpty())
    }

    @Test
    fun `setSearchQuery filters cached regions and cities independently`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedRegions = listOf(
                    UrnetworkCachedLocation(name = "Bavaria", countryCode = "DE", region = "Bavaria"),
                    UrnetworkCachedLocation(name = "Saxony", countryCode = "DE", region = "Saxony"),
                ),
                cachedCities = listOf(
                    UrnetworkCachedLocation(name = "Munich", countryCode = "DE", region = "Bavaria", city = "Munich"),
                    UrnetworkCachedLocation(name = "Warsaw", countryCode = "PL", city = "Warsaw"),
                ),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = false),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()

        v.setSearchQuery("mun")
        advanceUntilIdle()

        val state = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertEquals(emptyList(), state.regions)
        assertEquals("Munich", state.cities.single().name)
    }

    @Test
    fun `cached country with invalid code has blank flag and russian name`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedCountries = listOf(
                    UrnetworkCachedLocation(name = "Unknown", countryCode = "U"),
                    UrnetworkCachedLocation(name = "Germany", countryCode = "de"),
                ),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = false),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()

        val state = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertEquals("", state.countries[0].flag)
        assertEquals("", state.countries[0].nameRu)
        assertTrue(state.countries[1].flag.isNotBlank())
        assertTrue(state.countries[1].nameRu.isNotBlank())
    }

    @Test
    fun `blank search keeps countries regions cities and hides best matches`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedCountries = listOf(UrnetworkCachedLocation(name = "Germany", countryCode = "DE")),
                cachedRegions = listOf(
                    UrnetworkCachedLocation(name = "Bavaria", countryCode = "DE", region = "Bavaria"),
                ),
                cachedCities = listOf(
                    UrnetworkCachedLocation(name = "Munich", countryCode = "DE", city = "Munich"),
                ),
                cachedBestMatches = listOf(
                    UrnetworkCachedLocation(name = "Munich Top", countryCode = "DE", city = "Munich"),
                ),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = false),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()

        v.setSearchQuery("")
        advanceUntilIdle()

        val state = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertEquals(1, state.countries.size)
        assertEquals(1, state.regions.size)
        assertEquals(1, state.cities.size)
        assertTrue(state.bestMatches.isEmpty())
    }

    @Test
    fun `search query matches russian country name and country code`() = runTest {
        val store = ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore(
            UrnetworkConfig(
                cachedCountries = listOf(
                    UrnetworkCachedLocation(name = "Germany", countryCode = "DE"),
                    UrnetworkCachedLocation(name = "Poland", countryCode = "PL"),
                ),
            ),
        )
        val v = UrnetworkLocationsViewModel(
            FakeUrnetworkBridge(deviceAvailable = false),
            FakeSettingsRepo(),
            store,
            idleTunnel(),
        )
        advanceUntilIdle()

        v.setSearchQuery("de")
        advanceUntilIdle()

        val byCode = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertEquals("DE", byCode.countries.single().countryCode)

        v.setSearchQuery("гер")
        advanceUntilIdle()

        val byRuName = assertIs<UrnetworkSettingsUiState.Ready>(v.uiState.value)
        assertEquals("DE", byRuName.countries.single().countryCode)
    }
}
