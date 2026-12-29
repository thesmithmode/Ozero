package ru.ozero.app.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationItem
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkLocationSelectionComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun offlineAndConnectedActionsFollowLocationSelection() {
        val settings = settingsViewModel(insufficientBalance = false)
        val country = object : UrnetworkSdkBridge.LocationToken { override val countryCode = "DE" }
        val match = object : UrnetworkSdkBridge.LocationToken {
            override val countryCode = "DE"
            override val region = "Berlin"
            override val city = "Berlin"
        }
        val automatic = object : UrnetworkSdkBridge.LocationToken {
            override val countryCode = "DE"
            override val bestAvailable = true
        }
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
        val region = object : UrnetworkSdkBridge.LocationToken {
            override val countryCode = "DE"
            override val region = "Berlin"
        }
        val city = object : UrnetworkSdkBridge.LocationToken {
            override val countryCode = "DE"
            override val region = "Berlin"
            override val city = "Berlin"
        }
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
