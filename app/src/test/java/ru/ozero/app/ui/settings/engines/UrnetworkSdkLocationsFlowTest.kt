package ru.ozero.app.ui.settings.engines

import androidx.lifecycle.viewModelScope
import com.bringyour.sdk.ConnectLocation
import com.bringyour.sdk.ConnectLocationList
import com.bringyour.sdk.FilteredLocations
import com.bringyour.sdk.FilteredLocationsListener
import com.bringyour.sdk.LocationsViewController
import com.bringyour.sdk.Sub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import ru.ozero.engineurnetwork.SdkLocationToken
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

// The SDK's generated Go wrappers initialize native code even for a no-argument constructor.
@Implements(LocationsViewController::class, isInAndroidSdk = false, callThroughByDefault = false)
class LocationsControllerShadow {
    companion object {
        @JvmStatic
        @JvmName("__staticInitializer__")
        @Implementation
        fun initializeSdkClass() = Unit
    }

    val calls = mutableListOf<String>()
    lateinit var listener: FilteredLocationsListener
    var onStart: () -> Unit = {}
    var onFilter: (String) -> Unit = {}
    var failStart = false
    var failStop = false

    @Implementation
    fun addFilteredLocationsListener(value: FilteredLocationsListener): Sub? {
        listener = value
        calls += "listener"
        return null
    }

    @Implementation
    fun start() {
        calls += "start"
        onStart()
        check(!failStart)
    }

    @Implementation
    fun filterLocations(query: String) {
        calls += "filter:$query"
        onFilter(query)
        check(query != "broken")
    }

    @Implementation
    fun stop() {
        calls += "stop"
        check(!failStop)
    }

    @Implementation
    fun close() {
        calls += "close"
    }
}

@Implements(FilteredLocations::class, isInAndroidSdk = false, callThroughByDefault = false)
class FilteredResultsShadow {
    companion object {
        @JvmStatic
        @JvmName("__staticInitializer__")
        @Implementation
        fun initializeSdkClass() = Unit
    }

    var items: ConnectLocationList? = null

    @Implementation
    fun getCountries() = items

    @Implementation
    fun getRegions() = items

    @Implementation
    fun getCities() = items

    @Implementation
    fun getBestMatches() = items
}

@Implements(ConnectLocationList::class, isInAndroidSdk = false, callThroughByDefault = false)
class LocationListShadow {
    companion object {
        @JvmStatic
        @JvmName("__staticInitializer__")
        @Implementation
        fun initializeSdkClass() = Unit
    }

    val items = mutableListOf<ConnectLocation?>()

    @Implementation
    fun len() = items.size.toLong()

    @Implementation
    fun get(index: Long) = items[index.toInt()]
}

@Implements(ConnectLocation::class, isInAndroidSdk = false, callThroughByDefault = false)
class LocationRowShadow {
    companion object {
        @JvmStatic
        @JvmName("__staticInitializer__")
        @Implementation
        fun initializeSdkClass() = Unit
    }

    var label: String? = null
    var fallback: String? = null
    var code: String? = null
    var providers = 4
    var regionName = "region"
    var cityName = "city"

    @Implementation
    fun getName() = label

    @Implementation
    fun getCountry() = fallback

    @Implementation
    fun getCountryCode() = code

    @Implementation
    fun getProviderCount() = providers

    @Implementation
    fun getRegion() = regionName

    @Implementation
    fun getCity() = cityName

    @Implementation
    fun getStable(): Boolean {
        check(code != null)
        return false
    }

    @Implementation
    fun getStrongPrivacy(): Boolean {
        check(code != null)
        return true
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [34],
    manifest = Config.NONE,
    instrumentedPackages = ["com.bringyour.sdk"],
    shadows = [
        LocationsControllerShadow::class,
        FilteredResultsShadow::class,
        LocationListShadow::class,
        LocationRowShadow::class,
    ],
)
class UrnetworkSdkLocationsFlowTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = fakeUrnetworkConfigStore()
    private val fake = FakeUrnetworkBridge(connected = true, deviceAvailable = true)
    private val tunnel = activeTunnel()
    private var current = LocationsViewController()
    private val bridge = object : UrnetworkSdkBridge by fake {
        override fun openLocationsViewController() = current
    }
    private lateinit var model: UrnetworkLocationsViewModel
    private fun controller() = Shadow.extract<LocationsControllerShadow>(current)
    private fun ready() = assertIs<UrnetworkSettingsUiState.Ready>(model.uiState.value)

    @Before
    fun setup() {
        Dispatchers.setMain(dispatcher)
        model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, tunnel)
    }

    @After
    fun cleanup() {
        model.viewModelScope.cancel()
        Dispatchers.resetMain()
    }

    private fun row(name: String?, country: String?, code: String?) = ConnectLocation().also {
        val fields = Shadow.extract<LocationRowShadow>(it)
        fields.label = name
        fields.fallback = country
        fields.code = code
    }

    @Test
    fun cachedCountriesDoNotPreventAttachingOnceToTheActiveTunnel() = runTest(dispatcher) {
        model.viewModelScope.cancel()
        current = LocationsViewController()
        store.update { it.copy(cachedCountries = listOf(UrnetworkCachedLocation("Germany", "DE"))) }
        model = UrnetworkLocationsViewModel(bridge, FakeSettingsRepo(), store, tunnel)
        runCurrent()
        assertEquals("Germany", ready().countries.single().name)
        assertEquals(listOf("listener", "start", "filter:"), controller().calls)
        controller().listener.filteredLocationsChanged(batch(row("Oslo", "Norway", "NO")), "")
        advanceUntilIdle()
        assertEquals("Oslo", ready().countries.single().name)
        assertEquals(1, controller().calls.count { it == "start" })
    }

    @Test
    fun aSearchWithNoVisibleCountriesDoesNotReopenAWorkingCatalog() = runTest(dispatcher) {
        runCurrent()
        controller().listener.filteredLocationsChanged(batch(row("Oslo", "Norway", "NO")), "")
        runCurrent()
        model.setSearchQuery("no-match")
        advanceUntilIdle()
        assertTrue(ready().countries.isEmpty())
        assertEquals(listOf("listener", "start", "filter:", "filter:no-match"), controller().calls)
        model.setSearchQuery("")
        runCurrent()
        assertEquals("Oslo", ready().cities.single().name)
    }

    @Test
    fun nativeResultsUpdateAllListsAndPersistFallbackMetadata() = runTest(dispatcher) {
        runCurrent()
        val remote = controller()
        assertEquals(listOf("listener", "start", "filter:"), remote.calls)
        remote.listener.filteredLocationsChanged(null, "")
        runCurrent()
        assertTrue(store.config().first().cachedCountries.isEmpty())
        val filtered = FilteredLocations()
        val list = ConnectLocationList()
        Shadow.extract<LocationListShadow>(list).items.addAll(
            listOf(null, row("Berlin", "Germany", "DE"), row(null, "Sweden", "SE"), row(null, null, null)),
        )
        Shadow.extract<FilteredResultsShadow>(filtered).items = list
        remote.listener.filteredLocationsChanged(filtered, "")
        runCurrent()
        val saved = store.config().first()
        assertEquals(listOf("Berlin", "Sweden", "Unknown"), saved.cachedCountries.map { it.name })
        assertEquals(saved.cachedCountries, saved.cachedRegions)
        assertEquals(saved.cachedCountries, saved.cachedCities)
        assertEquals(saved.cachedCountries, saved.cachedBestMatches)
        val first = saved.cachedCountries.first()
        assertEquals(4, first.providerCount)
        assertFalse(first.isStable)
        assertTrue(first.isStrongPrivacy)
        assertTrue(saved.cachedCountries.last().isStable)
        assertFalse(saved.cachedCountries.last().isStrongPrivacy)
        assertTrue(ready().bestMatches.isEmpty())
        model.setSearchQuery("broken")
        runCurrent()
        assertTrue(ready().cities.isEmpty())
        model.setSearchQuery("sweden")
        runCurrent()
        assertEquals("Sweden", ready().bestMatches.single().name)
        assertEquals("filter:sweden", remote.calls.last())
        advanceUntilIdle()
        assertEquals(1, remote.calls.count { it == "start" })
    }

    private fun batch(vararg entries: ConnectLocation): FilteredLocations = FilteredLocations().also {
        val list = ConnectLocationList()
        Shadow.extract<LocationListShadow>(list).items.addAll(entries)
        Shadow.extract<FilteredResultsShadow>(it).items = list
    }

    @Test
    fun callbackWithoutQueryDoesNotReplaceCurrentSearchOrCachedCatalog() = runTest(dispatcher) {
        runCurrent()
        val listener = controller().listener
        listener.filteredLocationsChanged(batch(row("Oslo", "Norway", "NO")), "")
        runCurrent()
        model.setSearchQuery("capital")
        listener.filteredLocationsChanged(batch(row("Berlin", "Germany", "DE")), "capital")
        runCurrent()
        listener.filteredLocationsChanged(batch(row("Paris", "France", "FR")), null)
        runCurrent()
        assertEquals("Berlin", ready().countries.single().name)
        assertEquals("Berlin", ready().bestMatches.single().name)
        assertEquals("Oslo", store.config().first().cachedCountries.single().name)
        model.setSearchQuery("")
        runCurrent()
        assertEquals("Oslo", ready().countries.single().name)
    }

    @Test
    fun searchCallbacksNeverReplaceTheOfflineCatalogOrPopulateANewerSearch() = runTest(dispatcher) {
        runCurrent()
        val listener = controller().listener
        val berlin = row("Berlin", "Germany", "DE")
        val oslo = row("Oslo", "Norway", "NO")
        listener.filteredLocationsChanged(batch(berlin, oslo), "")
        runCurrent()
        model.setSearchQuery("Berlin")
        listener.filteredLocationsChanged(batch(berlin), "Berlin")
        runCurrent()
        assertEquals(listOf("Berlin"), ready().countries.map { it.name })
        assertEquals(listOf("Berlin", "Oslo"), store.config().first().cachedCountries.map { it.name })
        model.setSearchQuery("Oslo")
        listener.filteredLocationsChanged(batch(berlin), "Berlin")
        runCurrent()
        assertEquals(listOf("Oslo"), ready().countries.map { it.name })
        model.setSearchQuery("")
        runCurrent()
        assertEquals(listOf("Berlin", "Oslo"), ready().countries.map { it.name })
        assertTrue(ready().bestMatches.isEmpty())
    }

    @Test
    fun synchronousStartupCallbacksAreProvisionalUntilTheControllerSucceeds() = runTest(dispatcher) {
        runCurrent()
        val full = batch(row("Oslo", "Norway", "NO"))
        current = LocationsViewController()
        val failed = controller()
        failed.onStart = {
            failed.listener.filteredLocationsChanged(full, "")
            testScheduler.runCurrent()
        }
        failed.failStart = true
        model.refresh()
        runCurrent()
        assertTrue(store.config().first().cachedCities.isEmpty())

        current = LocationsViewController()
        val live = controller()
        live.onStart = {
            live.listener.filteredLocationsChanged(full, "")
            testScheduler.runCurrent()
        }
        model.refresh()
        runCurrent()
        assertEquals("Oslo", store.config().first().cachedCities.single().name)
    }

    @Test
    fun replacementRequestsBothTheFullCatalogAndTheAlreadyActiveSearch() = runTest(dispatcher) {
        runCurrent()
        model.setSearchQuery("capital")
        current = LocationsViewController()
        val next = controller()
        next.onFilter = { query ->
            val city = if (query.isEmpty()) "Oslo" else "Berlin"
            next.listener.filteredLocationsChanged(batch(row(city, "Germany", "DE")), query)
        }
        model.refresh()
        runCurrent()
        assertEquals(listOf("listener", "start", "filter:", "filter:capital"), next.calls)
        assertEquals("Berlin", ready().bestMatches.single().name)
        assertEquals("Oslo", store.config().first().cachedCities.single().name)
    }

    @Test
    fun failedRestoredSearchStillDisplaysLocalMatchesFromTheSuccessfullyStartedCatalog() = runTest(dispatcher) {
        runCurrent()
        model.setSearchQuery("broken")
        current = LocationsViewController()
        val next = controller()
        next.onFilter = { query ->
            if (query.isEmpty()) {
                val full = batch(row("Broken Hill", "Australia", "AU"), row("Berlin", "Germany", "DE"))
                next.listener.filteredLocationsChanged(full, "")
            }
        }
        model.refresh()
        runCurrent()
        assertEquals("Broken Hill", ready().cities.single().name)
        assertEquals(listOf("Broken Hill", "Berlin"), store.config().first().cachedCountries.map { it.name })
    }

    @Test
    fun matchingSdkSearchKeepsItsNativeSuggestionWhenUnrelatedSettingsChange() = runTest(dispatcher) {
        runCurrent()
        val listener = controller().listener
        val berlin = row("Berlin", "Germany", "DE")
        listener.filteredLocationsChanged(batch(berlin, row("Oslo", "Norway", "NO")), "")
        runCurrent()
        model.setSearchQuery("capital")
        listener.filteredLocationsChanged(batch(berlin), "capital")
        runCurrent()
        store.update { it.copy(fixedIpSize = !it.fixedIpSize) }
        runCurrent()
        assertEquals("Berlin", ready().bestMatches.single().name)
        assertIs<SdkLocationToken>(ready().bestMatches.single().location)
    }

    @Test
    fun anAlreadyQueuedCallbackFromAReleasedControllerCannotReplaceTheCatalog() = runTest(dispatcher) {
        runCurrent()
        val old = controller().listener
        current = LocationsViewController()
        model.refresh()
        runCurrent()
        controller().listener.filteredLocationsChanged(batch(row("Oslo", "Norway", "NO")), "")
        old.filteredLocationsChanged(batch(row("Berlin", "Germany", "DE")), "")
        runCurrent()
        assertEquals("Oslo", ready().countries.single().name)
        assertEquals("Oslo", store.config().first().cachedCountries.single().name)
    }

    @Test
    fun selectingRepeatedLiveResultUsesItsSdkIdentity() = runTest(dispatcher) {
        runCurrent()
        val filtered = FilteredLocations()
        controller().listener.filteredLocationsChanged(filtered, "")
        runCurrent()
        assertTrue(ready().countries.isEmpty())
        val list = ConnectLocationList()
        val berlin = row("Berlin", "Germany", "DE")
        Shadow.extract<LocationListShadow>(list).items.add(berlin)
        Shadow.extract<FilteredResultsShadow>(filtered).items = list
        model.setSearchQuery("Berlin")
        controller().listener.filteredLocationsChanged(filtered, "Berlin")
        runCurrent()
        // The second identical snapshot does not emit a new config to replace the live SDK token.
        controller().listener.filteredLocationsChanged(filtered, "Berlin")
        runCurrent()
        val token = assertIs<SdkLocationToken>(ready().countries.single().location)
        assertSame(berlin, token.sdk)
        model.selectLocation(token)
        assertSame(token, fake.lastConnectToLocation)
        assertEquals(0, fake.connectPreferredLocationCallCount.get())
        assertTrue(model.switchingCountry.value)
        tunnel.onDisconnecting()
        advanceUntilIdle()
        assertFalse(model.switchingCountry.value)
        assertEquals("DE", store.config().first().selectedLocation.countryCode)
    }

    @Test
    fun failedStartIsClosedBeforeRetryEvenWhenStoppingFails() = runTest(dispatcher) {
        val old = controller()
        old.failStart = true
        old.failStop = true
        runCurrent()
        assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
        assertEquals(listOf("listener", "start", "stop", "close"), old.calls)
        old.listener.filteredLocationsChanged(batch(row("Berlin", "Germany", "DE")), "")
        runCurrent()
        assertIs<UrnetworkSettingsUiState.NotConnected>(model.uiState.value)
        assertTrue(store.config().first().cachedCountries.isEmpty())
        model.setSearchQuery("Berlin")
        runCurrent()
        assertFalse("filter:Berlin" in old.calls)
        current = LocationsViewController()
        model.refresh()
        runCurrent()
        assertEquals(1, old.calls.count { it == "close" })
        assertEquals(listOf("listener", "start", "filter:", "filter:Berlin"), controller().calls)
        val clear = UrnetworkLocationsViewModel::class.java.getDeclaredMethod("onCleared")
        clear.isAccessible = true
        clear.invoke(model)
        clear.invoke(model)
        assertEquals(listOf("stop", "close"), controller().calls.takeLast(2))
        assertEquals(1, controller().calls.count { it == "close" })
    }
}
