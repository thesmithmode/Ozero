package ru.ozero.app.ui

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.SettingsTestTags
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationItem
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficTestTags
import ru.ozero.app.ui.settings.engines.UrnetworkSharedTrafficViewModel
import ru.ozero.app.ui.settings.engines.singboxChainTestViewModel
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.DayBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge.LocationToken
import ru.ozero.engineurnetwork.UrnetworkWindowType

internal class RootNavigationScreensFixture {
    val rule = createAndroidComposeRule<ComponentActivity>()

    val owner: ViewModelStoreOwner = object : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }
    val events = mutableListOf<TopScreen>()
    var backClicks = 0

    inline fun <reified V : ViewModel> register(instance: V) {
        val factory = object : ViewModelProvider.Factory {
            override fun <T : ViewModel> create(modelClass: Class<T>): T = requireNotNull(modelClass.cast(instance))
        }
        rule.runOnUiThread { ViewModelProvider(owner, factory)[V::class.java] }
    }

    fun render(screen: TopScreen, main: MainViewModel = mockk(relaxed = true)) {
        register(singboxChainTestViewModel())
        val destination = RootNavigationDestination(
            screen = screen,
            onBack = { backClicks++ },
            onConnectClick = { error("Unexpected connect") },
            onOpenEngineParams = { error("Unexpected engine") },
            destinations = TopScreen.entries.associateWith { target -> { events += target } },
        )
        val renderer = rootNavigationScreensRenderer(main)
        rule.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                OzeroTheme { renderer(destination) }
            }
        }
    }

    fun scroll(matcher: SemanticsMatcher) {
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).performScrollToNode(matcher)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w480dp-h1100dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RootNavigationLocationsFlowTest {
    private val fixture = RootNavigationScreensFixture()

    @get:Rule val rule = fixture.rule

    private data class Location(
        override val countryCode: String,
        override val region: String? = null,
        override val city: String? = null,
        override val bestAvailable: Boolean = false,
    ) : LocationToken

    private fun item(name: String, location: Location, featured: Boolean = false) = UrnetworkLocationItem(
        location, name, name, location.countryCode, "🇺🇸", if (featured) 13 else 0,
        isStable = !featured,
        isStrongPrivacy = featured,
    )

    private fun registerSettings(insufficient: MutableStateFlow<Boolean> = MutableStateFlow(false)) {
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { settings.insufficientBalance } returns insufficient
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(true)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(2048L)
        fixture.register(settings)
    }

    @Test
    @Config(qualifiers = "ja-w360dp-h640dp-mdpi")
    fun returningFromTrafficAfterDisconnectReplacesTheWarningAndOldLocations() {
        val insufficient = MutableStateFlow(true)
        registerSettings(insufficient)
        val country = item("United States", Location("US"))
        val city = item("Portland", Location("US", city = "Portland"))
        val ready = UrnetworkSettingsUiState.Ready(
            listOf(country), emptyList(), listOf(city), emptyList(), country.location, providePaused = false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        fixture.register(locations)
        val unpaid = MutableStateFlow(0L)
        val traffic = mockk<UrnetworkSharedTrafficViewModel>()
        every { traffic.unpaidBytes } returns unpaid
        every { traffic.isLoading } returns MutableStateFlow(true)
        every { traffic.dailyBytes } returns MutableStateFlow(emptyList<DayBytes>())
        fixture.register(traffic)
        fixture.openExpertSettings()
        fixture.openSettingsRow("settings_urnetwork_row")
        assertEquals("ja", rule.activity.resources.configuration.locales[0].language)
        val warning = rule.activity.getString(R.string.urnetwork_insufficient_balance_title)
        rule.onNodeWithText(warning).assertIsDisplayed()
        val shared = rule.activity.getString(R.string.urnetwork_shared_traffic_title)
        fixture.scroll(hasText(shared))
        rule.onNodeWithText(shared).performScrollTo().assertIsDisplayed().performClick()
        rule.onNodeWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertIsDisplayed()
        rule.runOnIdle {
            unpaid.value = 4096L
            insufficient.value = false
            state.value = UrnetworkSettingsUiState.NotConnected
        }
        rule.onNodeWithTag(UrnetworkSharedTrafficTestTags.LOADING).assertDoesNotExist()
        rule.onNodeWithText(formatBytes(4096L)).performScrollTo().assertIsDisplayed()
        fixture.back()
        val connect = rule.activity.getString(R.string.urnetwork_location_connect_first)
        rule.onNodeWithText(connect).assertIsDisplayed()
        rule.onNodeWithText(warning).assertDoesNotExist()
        rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)).assertDoesNotExist()
        rule.runOnIdle { state.value = ready.copy(selectedLocation = city.location) }
        rule.onNodeWithText(connect).assertDoesNotExist()
        fixture.scroll(hasText(country.name))
        rule.onNodeWithText(country.name).performScrollTo().assertIsDisplayed().assertIsNotSelected()
        fixture.scroll(hasText(city.name))
        rule.onNodeWithText(city.name).performScrollTo().assertIsDisplayed().assertIsSelected()
        rule.onNodeWithContentDescription(rule.activity.getString(R.string.settings_back))
            .assertIsDisplayed().performClick()
        rule.onNodeWithTag(SettingsTestTags.BACK).assertIsDisplayed()
    }

    @Test
    fun locationRowsSelectPreciseTokenAndSearchClearRestoresAutomaticChoice() {
        registerSettings()
        val country = item("United States", Location("US"))
        val region = item("Oregon", Location("US", "OR"))
        val city = item("Portland", Location("US", "OR", "Portland"))
        val match = item("Seattle", Location("US", "WA", "Seattle"), featured = true)
        val ready = UrnetworkSettingsUiState.Ready(
            listOf(country),
            listOf(region),
            listOf(city),
            listOf(match),
            selectedLocation = null,
            providePaused = false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val query = MutableStateFlow("")
        every { locations.uiState } returns state
        every { locations.searchQuery } returns query
        every { locations.setSearchQuery(any()) } answers { query.value = firstArg() }
        every { locations.selectLocation(any()) } answers { state.value = ready.copy(selectedLocation = firstArg()) }
        every { locations.selectLocation(null) } answers { state.value = ready }
        fixture.register(locations)
        fixture.render(TopScreen.UrnetworkEngineSettings)
        val shared = rule.activity.getString(R.string.urnetwork_shared_traffic_title)
        rule.onNodeWithText(shared).performClick()
        rule.runOnIdle { assertEquals(listOf(TopScreen.UrnetworkSharedTraffic), fixture.events) }
        val automatic = rule.activity.getString(R.string.urnetwork_location_best_available)
        fixture.scroll(hasText(automatic))
        rule.onNodeWithText(automatic).assertIsSelected()
        listOf(match, country, region, city).forEach { row ->
            fixture.scroll(hasText(row.name))
            rule.onNodeWithText(row.name).assertIsNotSelected().performClick()
            rule.onNodeWithText(row.name).assertIsSelected()
            verify(exactly = 1) { locations.selectLocation(row.location) }
        }
        fixture.scroll(hasText(match.name))
        rule.onNodeWithText(match.name).assertIsNotSelected().assertTextContains("13")
            .assertTextContains("☁️").assertTextContains("🕶️")
        fixture.scroll(hasText(automatic))
        rule.onNodeWithText(automatic).assertIsNotSelected().performClick()
        rule.onNodeWithText(automatic).assertIsSelected()
        verify(exactly = 1) { locations.selectLocation(null) }
        fixture.scroll(hasSetTextAction())
        rule.onNode(hasSetTextAction()).performTextReplacement("Oregon")
        rule.onNodeWithText(automatic).assertDoesNotExist()
        rule.onNode(hasClickAction() and hasAnyAncestor(hasSetTextAction())).performClick()
        rule.runOnIdle { assertEquals("", query.value) }
        fixture.scroll(hasText(automatic))
        rule.onNodeWithText(automatic).assertIsSelected()
    }
}
