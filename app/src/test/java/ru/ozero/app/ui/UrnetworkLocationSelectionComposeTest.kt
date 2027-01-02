package ru.ozero.app.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.FakeSettingsRepo
import ru.ozero.app.ui.settings.engines.FakeUrnetworkBridge
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationItem
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.settings.engines.idleTunnel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.InMemoryUrnetworkConfigStore
import ru.ozero.engineurnetwork.UrnetworkCachedLocation
import ru.ozero.engineurnetwork.UrnetworkConfig
import ru.ozero.engineurnetwork.UrnetworkLocationSelection
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkLocationSelectionComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun citySelectionSurvivesReopeningAndBestAvailableClearsIt() {
        val city = UrnetworkCachedLocation("Munich", "DE", "Bavaria", "Munich", providerCount = 1)
        val store = InMemoryUrnetworkConfigStore(UrnetworkConfig(cachedCities = listOf(city)))
        val repository = FakeSettingsRepo()
        val bridge = FakeUrnetworkBridge()
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                requireNotNull(modelClass.cast(UrnetworkLocationsViewModel(bridge, repository, store, idleTunnel())))
        }
        fun newLocations(): UrnetworkLocationsViewModel {
            owner.viewModelStore.clear()
            return ViewModelProvider(owner, factory)[UrnetworkLocationsViewModel::class.java]
        }
        try {
            lateinit var initial: UrnetworkLocationsViewModel
            rule.runOnUiThread { initial = newLocations() }
            val locations = mutableStateOf(initial)
            val settings = settingsViewModel(insufficientBalance = false)
            rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations.value) } }
            rule.waitUntil(5_000) { locations.value.uiState.value is UrnetworkSettingsUiState.Ready }
            val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            scroll.performScrollToNode(hasText("Munich"))
            rule.onNodeWithText("Munich").assertIsNotSelected().performClick().assertIsSelected()
            val selected = UrnetworkLocationSelection("DE", "Bavaria", "Munich")
            rule.waitUntil(5_000) { store.snapshot.selectedLocation == selected }
            rule.runOnIdle {
                assertEquals("DE", repository.countryCodeUpdates.last())
                assertEquals(selected, bridge.lastPreferredLocation)
                locations.value = newLocations()
            }
            rule.waitUntil(5_000) { locations.value.uiState.value is UrnetworkSettingsUiState.Ready }
            scroll.performScrollToNode(hasText("Munich"))
            rule.onNodeWithText("Munich").assertIsSelected()
            val best = ApplicationProvider.getApplicationContext<Application>()
                .getString(R.string.urnetwork_location_best_available)
            scroll.performScrollToNode(hasText(best))
            rule.onNodeWithText(best).assertIsNotSelected().performClick().assertIsSelected()
            rule.waitUntil(5_000) { store.snapshot.selectedLocation == UrnetworkLocationSelection.EMPTY }
            rule.runOnIdle {
                assertEquals(null, repository.countryCodeUpdates.last())
                assertEquals(null, bridge.lastPreferredLocation)
                locations.value = newLocations()
            }
            rule.waitUntil(5_000) { locations.value.uiState.value is UrnetworkSettingsUiState.Ready }
            scroll.performScrollToNode(hasText(best))
            rule.onNodeWithText(best).assertIsSelected()
            scroll.performScrollToNode(hasText("Munich"))
            rule.onNodeWithText("Munich").assertIsNotSelected()
        } finally {
            rule.runOnUiThread { owner.viewModelStore.clear() }
        }
    }

    @Test
    fun offlineAndConnectedActionsFollowLocationSelection() {
        val settings = settingsViewModel(insufficientBalance = false)
        val country = LocationToken()
        val match = LocationToken(region = "Berlin", city = "Berlin")
        val automatic = LocationToken(bestAvailable = true)
        val countryItem = UrnetworkLocationItem(country, "Germany", "Germany", "DE", "", 1)
        val matchItem = UrnetworkLocationItem(match, "Best Berlin", "Best Berlin", "DE", "", 1)
        val ready = UrnetworkSettingsUiState.Ready(
            listOf(countryItem), emptyList(), emptyList(), listOf(matchItem), null, false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.NotConnected)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        every { locations.selectLocation(any()) } answers {
            state.value = (state.value as UrnetworkSettingsUiState.Ready).copy(selectedLocation = firstArg())
        }
        val handler = mockk<UriHandler>(relaxed = true)
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) }
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val best = app.getString(R.string.urnetwork_location_best_available)
        rule.onNodeWithText(app.getString(R.string.urnetwork_location_connect_first)).assertIsDisplayed()
        rule.onNodeWithText(best).assertDoesNotExist()
        rule.onNodeWithText("Germany").assertDoesNotExist()
        verify(exactly = 0) { locations.selectLocation(any()) }
        rule.runOnIdle { state.value = ready }
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val checkIp = app.getString(R.string.urnetwork_check_ip)
        scroll.performScrollToNode(hasText(checkIp))
        rule.onNodeWithText(checkIp).performScrollTo().performClick()
        verify(exactly = 1) { handler.openUri("https://ur.io/ip") }
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsSelected()
        scroll.performScrollToNode(hasText("Best Berlin"))
        rule.onNodeWithText("Best Berlin").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(match) }
        scroll.performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(country) }
        scroll.performScrollToNode(hasText("Best Berlin"))
        rule.onNodeWithText("Best Berlin").assertIsNotSelected()
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(null) }
        scroll.performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").assertIsNotSelected()
        rule.runOnIdle { state.value = ready.copy(selectedLocation = automatic) }
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsSelected()
    }

    @Test
    fun regionAndCitySelectionAndReturnToBestAvailable() {
        val settings = settingsViewModel(insufficientBalance = true)
        val region = LocationToken(region = "Berlin")
        val city = LocationToken(region = "Berlin", city = "Berlin")
        val regionItem = UrnetworkLocationItem(region, "Berlin region", "Berlin region", "DE", "", 0)
        val cityItem = UrnetworkLocationItem(city, "Berlin city", "Berlin city", "DE", "", 1)
        val initial = UrnetworkSettingsUiState.Ready(
            emptyList(), listOf(regionItem), listOf(cityItem), emptyList(), null, false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(initial)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        every { locations.selectLocation(any()) } answers {
            state.value = (state.value as UrnetworkSettingsUiState.Ready).copy(selectedLocation = firstArg())
        }
        rule.setContent {
            OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        rule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertIsDisplayed()
        rule.onNodeWithText(app.getString(R.string.urnetwork_insufficient_balance_body)).assertIsDisplayed()
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val best = app.getString(R.string.urnetwork_location_best_available)
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsSelected()
        scroll.performScrollToNode(hasText("Berlin region"))
        rule.onNodeWithText("Berlin region").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(region) }
        scroll.performScrollToNode(hasText("Berlin city"))
        rule.onNodeWithText("Berlin city").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(city) }
        scroll.performScrollToNode(hasText("Berlin region"))
        rule.onNodeWithText("Berlin region").assertIsNotSelected()
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(null) }
    }

    @Test
    fun sameNamedLocationsRemainDistinctAndIpHandlerFailureDoesNotBlockSelection() {
        val settings = settingsViewModel(insufficientBalance = false)
        val germany = LocationToken(countryCode = "DE")
        val otherCountry = LocationToken(countryCode = "AT")
        val germanCity = LocationToken(countryCode = "DE", region = "Central", city = "Springfield")
        val otherCity = LocationToken(countryCode = "AT", region = "Central", city = "Springfield")
        val germanRegion = LocationToken(countryCode = "DE", region = "Central")
        val otherRegion = LocationToken(countryCode = "AT", region = "Central")
        fun item(token: LocationToken, name: String) = UrnetworkLocationItem(token, name, name, "", "", 1)
        val ready = UrnetworkSettingsUiState.Ready(
            listOf(item(germany, "German country"), item(otherCountry, "Other country")),
            listOf(item(germanRegion, "German region"), item(otherRegion, "Other region")),
            listOf(item(germanCity, "German city"), item(otherCity, "Other city")),
            listOf(item(germanCity, "German match"), item(otherCity, "Other match")),
            germanCity, false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        every { locations.selectLocation(any()) } answers {
            state.value = (state.value as UrnetworkSettingsUiState.Ready).copy(selectedLocation = firstArg())
        }
        val handler = mockk<UriHandler>()
        every { handler.openUri(any()) } throws IllegalStateException("No handler")
        rule.setContent {
            CompositionLocalProvider(LocalUriHandler provides handler) {
                OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) }
            }
        }
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val checkIp = ApplicationProvider.getApplicationContext<Application>().getString(R.string.urnetwork_check_ip)
        scroll.performScrollToNode(hasText(checkIp))
        rule.onNodeWithText(checkIp).performScrollTo().performClick()
        verify(exactly = 1) { handler.openUri("https://ur.io/ip") }
        scroll.performScrollToNode(hasText("German match"))
        rule.onNodeWithText("German match").assertIsSelected()
        rule.onNodeWithText("Other match").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(otherCity) }
        scroll.performScrollToNode(hasText("German city"))
        rule.onNodeWithText("German city").assertIsNotSelected()
        rule.onNodeWithText("Other city").assertIsSelected()
        scroll.performScrollToNode(hasText("Other region"))
        rule.onNodeWithText("Other region").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(otherRegion) }
        rule.onNodeWithText("German region").assertIsNotSelected()
        scroll.performScrollToNode(hasText("Other country"))
        rule.onNodeWithText("Other country").assertIsNotSelected().performClick().assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(otherCountry) }
        rule.onNodeWithText("German country").assertIsNotSelected()
    }

    @Test
    fun searchHidesBestChoiceAndClearingItRestoresSelection() {
        val settings = settingsViewModel(insufficientBalance = false)
        val country = LocationToken()
        val item = UrnetworkLocationItem(country, "Germany", "Germany", "DE", "", 1)
        val state = MutableStateFlow<UrnetworkSettingsUiState>(
            UrnetworkSettingsUiState.Ready(listOf(item), emptyList(), emptyList(), emptyList(), country, false),
        )
        val query = MutableStateFlow("")
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns query
        every { locations.setSearchQuery(any()) } answers { query.value = firstArg() }
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }
        val best = ApplicationProvider.getApplicationContext<Application>()
            .getString(R.string.urnetwork_location_best_available)
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        fun bestIndex() = scroll.fetchSemanticsNode().config[SemanticsProperties.IndexForKey]("best")
        assertTrue(bestIndex() >= 0)
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsNotSelected()
        scroll.performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").assertIsSelected()
        scroll.performScrollToNode(hasSetTextAction())
        rule.onNode(hasSetTextAction()).performTextReplacement("Ger")
        assertEquals(-1, bestIndex())
        verify(exactly = 1) { locations.setSearchQuery("Ger") }
        rule.onNode(hasSetTextAction()).performTextReplacement("")
        assertTrue(bestIndex() >= 0)
        scroll.performScrollToNode(hasText(best))
        rule.onNodeWithText(best).assertIsNotSelected()
        scroll.performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").assertIsSelected()
        verify(exactly = 0) { locations.selectLocation(any()) }
    }

    @Test
    fun replacingCachedRegionsWhileSearchingPreservesQueryAndSelectsOnlyTheNewCatalog() {
        val berlin = UrnetworkCachedLocation("Berlin", "DE", "Berlin", providerCount = 2)
        val bern = UrnetworkCachedLocation("Bern", "CH", "Bern", providerCount = 3)
        val bavaria = UrnetworkCachedLocation("Bavaria", "DE", "Bavaria", providerCount = 1)
        val previous = UrnetworkLocationSelection("DE", "Berlin", null)
        val replacement = UrnetworkLocationSelection("CH", "Bern", null)
        val store = InMemoryUrnetworkConfigStore(
            UrnetworkConfig(cachedRegions = listOf(berlin), selectedLocation = previous),
        )
        val repository = FakeSettingsRepo()
        val bridge = FakeUrnetworkBridge()
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore = ViewModelStore()
        }
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                requireNotNull(modelClass.cast(UrnetworkLocationsViewModel(bridge, repository, store, idleTunnel())))
        }
        try {
            lateinit var locations: UrnetworkLocationsViewModel
            rule.runOnUiThread {
                locations = ViewModelProvider(owner, factory)[UrnetworkLocationsViewModel::class.java]
            }
            val settings = settingsViewModel(insufficientBalance = false)
            rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }
            rule.waitUntil(5_000) { locations.uiState.value is UrnetworkSettingsUiState.Ready }
            val app = ApplicationProvider.getApplicationContext<Application>()
            val connectFirst = app.getString(R.string.urnetwork_location_connect_first)
            val best = app.getString(R.string.urnetwork_location_best_available)
            val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
            scroll.performScrollToNode(hasSetTextAction())
            rule.onNode(hasSetTextAction()).performTextReplacement("Ber")
            scroll.performScrollToNode(hasText("Berlin"))
            rule.onNodeWithText("Berlin").assertIsEnabled().assertIsSelected()

            rule.runOnIdle { store.inject { it.copy(cachedRegions = emptyList()) } }
            rule.waitUntil(5_000) { locations.uiState.value == UrnetworkSettingsUiState.NotConnected }
            rule.onNodeWithText(connectFirst).assertExists()
            rule.onNodeWithText("Berlin").assertDoesNotExist()
            rule.onNode(hasSetTextAction()).assertDoesNotExist()
            rule.onNodeWithText(best).assertDoesNotExist()

            rule.runOnIdle { store.inject { it.copy(cachedRegions = listOf(bern, bavaria)) } }
            rule.waitUntil(5_000) { locations.uiState.value is UrnetworkSettingsUiState.Ready }
            scroll.performScrollToNode(hasSetTextAction())
            rule.onNode(hasSetTextAction() and hasText("Ber")).assertExists()
            scroll.performScrollToNode(hasText("Bern"))
            rule.onNodeWithText("Bern").assertIsEnabled().assertIsNotSelected()
            rule.onNodeWithText("Berlin").assertDoesNotExist()
            rule.onNodeWithText("Bavaria").assertDoesNotExist()
            rule.runOnIdle {
                val ready = locations.uiState.value as UrnetworkSettingsUiState.Ready
                assertEquals(listOf("Bern"), ready.regions.map { it.name })
                assertEquals(previous, store.snapshot.selectedLocation)
                assertTrue(repository.countryCodeUpdates.isEmpty())
            }
            scroll.performScrollToNode(hasSetTextAction())
            rule.onNode(hasSetTextAction()).performTextReplacement("")
            scroll.performScrollToNode(hasText(best))
            rule.onNodeWithText(best).assertIsNotSelected()
            scroll.performScrollToNode(hasText("Bavaria"))
            rule.onNodeWithText("Bavaria").assertIsEnabled().assertIsNotSelected()
            rule.runOnIdle {
                val ready = locations.uiState.value as UrnetworkSettingsUiState.Ready
                assertEquals(listOf("Bern", "Bavaria"), ready.regions.map { it.name })
            }
            scroll.performScrollToNode(hasText("Bern"))
            rule.onNodeWithText("Bern").performClick().assertIsSelected()
            rule.waitUntil(5_000) { store.snapshot.selectedLocation == replacement }
            rule.runOnIdle {
                assertEquals(listOf("CH"), repository.countryCodeUpdates)
                assertEquals(replacement, bridge.lastPreferredLocation)
                assertEquals(0, bridge.connectToCallCount.get())
                assertEquals(0, bridge.connectPreferredLocationCallCount.get())
            }
        } finally {
            rule.runOnUiThread { owner.viewModelStore.clear() }
        }
    }

    @Test
    fun settingsChangesFromViewModelUpdateTheOpenScreen() {
        val settings = settingsViewModel(insufficientBalance = false)
        val mode = MutableStateFlow(UrnetworkWindowType.AUTO)
        val network = MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        val fixed = MutableStateFlow(false)
        val direct = MutableStateFlow(false)
        every { settings.windowType } returns mode
        every { settings.provideNetworkMode } returns network
        every { settings.fixedIpSize } returns fixed
        every { settings.allowDirect } returns direct
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns MutableStateFlow(
            UrnetworkSettingsUiState.Ready(emptyList(), emptyList(), emptyList(), emptyList(), null, false),
        )
        every { locations.searchQuery } returns MutableStateFlow("")
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val wifi = app.getString(R.string.urnetwork_provide_network_mode_wifi)
        val all = app.getString(R.string.urnetwork_provide_network_mode_all)
        val auto = app.getString(R.string.urnetwork_mode_auto)
        val speed = app.getString(R.string.urnetwork_mode_speed)
        scroll.performScrollToNode(hasText(all))
        rule.onNodeWithText(wifi).assertIsSelected()
        rule.onNodeWithText(auto).assertIsSelected()
        val fixedToggle = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_fixed_ip")))
        val privacyToggle = rule.onNode(
            isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_enhanced_anonymization")),
        )
        fixedToggle.performScrollTo().assertIsOff()
        privacyToggle.performScrollTo().assertIsOn()

        rule.runOnIdle {
            mode.value = UrnetworkWindowType.SPEED
            network.value = UrnetworkProvideNetworkMode.ALL
            fixed.value = true
            direct.value = true
        }
        scroll.performScrollToNode(hasText(all))
        rule.onNodeWithText(all).assertIsSelected()
        rule.onNodeWithText(wifi).assertIsNotSelected()
        rule.onNodeWithText(speed).assertIsSelected()
        rule.onNodeWithText(auto).assertIsNotSelected()
        fixedToggle.performScrollTo().assertIsOn()
        privacyToggle.performScrollTo().assertIsOff()
        verify(exactly = 0) { settings.selectWindowType(any()) }
        verify(exactly = 0) { settings.selectProvideNetworkMode(any()) }
    }

    @Test
    fun locationsInSameCountryOnlySelectMatchingRegionAndCity() {
        val settings = settingsViewModel(insufficientBalance = false)
        val berlin = LocationToken(region = "Berlin", city = "Berlin")
        val hamburg = LocationToken(region = "Hamburg", city = "Hamburg")
        val potsdam = LocationToken(region = "Berlin", city = "Potsdam")
        val berlinRegion = LocationToken(region = "Berlin")
        val hamburgRegion = LocationToken(region = "Hamburg")
        fun item(token: LocationToken, name: String) = UrnetworkLocationItem(token, name, name, "DE", "", 1)
        val ready = UrnetworkSettingsUiState.Ready(
            emptyList(), listOf(item(berlinRegion, "Berlin region"), item(hamburgRegion, "Hamburg region")),
            listOf(item(berlin, "Berlin city"), item(hamburg, "Hamburg city")),
            listOf(item(berlin, "Berlin match"), item(hamburg, "Hamburg match"), item(potsdam, "Potsdam match")),
            berlin, false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        every { locations.selectLocation(any()) } answers {
            state.value = (state.value as UrnetworkSettingsUiState.Ready).copy(selectedLocation = firstArg())
        }
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        scroll.performScrollToNode(hasText("Berlin match"))
        rule.onNodeWithText("Berlin match").assertIsSelected()
        rule.onNodeWithText("Hamburg match").assertIsNotSelected()
        rule.onNodeWithText("Potsdam match").assertIsNotSelected()
        scroll.performScrollToNode(hasText("Berlin city"))
        rule.onNodeWithText("Berlin city").assertIsSelected()
        rule.onNodeWithText("Hamburg city").assertIsNotSelected()
        scroll.performScrollToNode(hasText("Berlin region"))
        rule.onNodeWithText("Berlin region").assertIsNotSelected().performClick().assertIsSelected()
        rule.onNodeWithText("Hamburg region").assertIsNotSelected()
        verify(exactly = 1) { locations.selectLocation(berlinRegion) }
        scroll.performScrollToNode(hasText("Berlin match"))
        rule.onNodeWithText("Berlin match").assertIsNotSelected()
        rule.onNodeWithText("Potsdam match").assertIsNotSelected()
    }

    private class LocationToken(
        override val countryCode: String = "DE",
        override val region: String? = null,
        override val city: String? = null,
        override val bestAvailable: Boolean = false,
    ) : UrnetworkSdkBridge.LocationToken

    private fun settingsViewModel(insufficientBalance: Boolean): UrnetworkEngineSettingsViewModel {
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { settings.insufficientBalance } returns MutableStateFlow(insufficientBalance)
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(0L)
        return settings
    }
}
