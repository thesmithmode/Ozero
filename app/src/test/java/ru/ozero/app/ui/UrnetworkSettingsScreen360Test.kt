package ru.ozero.app.ui

import android.app.Application
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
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
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.UrnetworkEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkLocationItem
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkSdkBridge
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkSettingsScreen360Test {
    @get:Rule val rule = createComposeRule()

    @Test
    fun sharedSettingsCardMatchesDesktopAt360Dp() {
        lateinit var view: View
        var clicks = 0
        rule.setContent {
            view = LocalView.current
            UrnetworkSettingsComparisonFixture { clicks++ }
        }
        val viewport = rule.onNodeWithTag("urnetwork_card_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "urnetwork-card-shared-360.png") }
        rule.onNodeWithText("Shared traffic").performClick()
        rule.runOnIdle { assertEquals(1, clicks) }
    }

    @Test
    fun sharedLocationRowsRetainSelectionAt360Dp() {
        lateinit var view: View
        val selected = mutableStateOf("Germany")
        val names = mutableStateOf(listOf("Germany", "Japan"))
        rule.setContent {
            view = LocalView.current
            UrnetworkLocationsComparisonFixture(selected, names.value)
        }
        val viewport = rule.onNodeWithTag("urnetwork_locations_viewport").assertIsDisplayed()
        assertEquals(360.dp, viewport.getUnclippedBoundsInRoot().right - viewport.getUnclippedBoundsInRoot().left)
        val bounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, bounds, "urnetwork-locations-shared-360.png") }
        rule.onNodeWithTag("urnetwork_fixture_Japan").performClick().assertIsSelected()
        rule.runOnIdle { names.value = names.value.reversed() }
        rule.onNodeWithTag("urnetwork_fixture_Japan").assertIsSelected()
        assertEquals("Japan", selected.value)
    }

    @Test
    fun notConnectedAndReadyShowRealScreensAt360Dp() {
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        val window = MutableStateFlow(UrnetworkWindowType.AUTO)
        val fixedIp = MutableStateFlow(false)
        val direct = MutableStateFlow(false)
        val provide = MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.windowType } returns window
        every { settings.fixedIpSize } returns fixedIp
        every { settings.allowDirect } returns direct
        every { settings.provideNetworkMode } returns provide
        every { settings.selectWindowType(any()) } answers { window.value = firstArg() }
        every { settings.toggleFixedIpSize(any()) } answers { fixedIp.value = firstArg() }
        every { settings.toggleAllowDirect(any()) } answers { direct.value = firstArg() }
        every { settings.selectProvideNetworkMode(any()) } answers { provide.value = firstArg() }
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(0L)
        val germany = object : UrnetworkSdkBridge.LocationToken {
            override val countryCode = "DE"
        }
        val country = UrnetworkLocationItem(germany, "Germany", "Germany", "DE", "🇩🇪", 15)
        val state = MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.Loading)
        val query = MutableStateFlow("")
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns query
        every { locations.setSearchQuery(any()) } answers { query.value = firstArg() }
        lateinit var view: View
        var trafficOpens = 0
        var backs = 0
        rule.setContent {
            view = LocalView.current
            OzeroTheme {
                Box(Modifier.size(360.dp, 720.dp).testTag("ur_screen_360")) {
                    UrnetworkEngineSettingsScreen({ backs++ }, { trafficOpens++ }, settings, locations)
                }
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val viewport = rule.onNodeWithTag("ur_screen_360").assertIsDisplayed()
        val bounds = viewport.getUnclippedBoundsInRoot()
        assertEquals(360.dp, bounds.right - bounds.left)
        assertEquals(720.dp, bounds.bottom - bounds.top)
        rule.onNodeWithText(app.getString(R.string.urnetwork_settings_title)).assertIsDisplayed()
        val loadingBounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle {
            saveComparisonScreenshot(view, loadingBounds, "urnetwork-loading-360.png")
            state.value = UrnetworkSettingsUiState.NotConnected
        }
        rule.waitForIdle()
        rule.onNodeWithText(app.getString(R.string.urnetwork_balance_empty)).assertIsDisplayed()
        rule.onNodeWithText(app.getString(R.string.urnetwork_location_connect_first)).assertIsDisplayed()
        val offlineBounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle {
            saveComparisonScreenshot(view, offlineBounds, "urnetwork-offline-360.png")
            state.value = UrnetworkSettingsUiState.Ready(
                listOf(country), emptyList(), emptyList(), emptyList(), selectedLocation = null, providePaused = false,
            )
        }
        rule.waitForIdle()
        val readyBounds = viewport.fetchSemanticsNode().boundsInRoot
        rule.runOnIdle { saveComparisonScreenshot(view, readyBounds, "urnetwork-ready-360.png") }
        checkNetworkAndModeChoices(app, settings)
        checkLocationsAndNavigation(app, locations, germany, query, { trafficOpens }, { backs })
    }

    private fun checkNetworkAndModeChoices(app: Application, settings: UrnetworkEngineSettingsViewModel) {
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val wifi = app.getString(R.string.urnetwork_provide_network_mode_wifi)
        val all = app.getString(R.string.urnetwork_provide_network_mode_all)
        scroll.performScrollToNode(hasText(all))
        rule.onNodeWithText(wifi).assertIsSelected()
        rule.onNodeWithText(all).performClick().assertIsSelected()
        verify(exactly = 1) { settings.selectProvideNetworkMode(UrnetworkProvideNetworkMode.ALL) }
        rule.onNodeWithText(wifi).performClick().assertIsSelected()
        verify(exactly = 1) { settings.selectProvideNetworkMode(UrnetworkProvideNetworkMode.WIFI) }
        val quality = app.getString(R.string.urnetwork_mode_quality)
        scroll.performScrollToNode(hasText(quality))
        rule.onNodeWithText(quality).performClick().assertIsSelected()
        verify(exactly = 1) { settings.selectWindowType(UrnetworkWindowType.QUALITY) }
        val speed = app.getString(R.string.urnetwork_mode_speed)
        rule.onNodeWithText(speed).performClick().assertIsSelected()
        verify(exactly = 1) { settings.selectWindowType(UrnetworkWindowType.SPEED) }
        val fixed = rule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_fixed_ip")))
        val privacy = rule.onNode(
            isToggleable() and hasAnyAncestor(hasTestTag("urnetwork_toggle_enhanced_anonymization")),
        )
        fixed.performScrollTo().assertIsOff().performClick().assertIsOn()
        privacy.performScrollTo().assertIsOn().performClick().assertIsOff()
        verify(exactly = 1) { settings.toggleFixedIpSize(true) }
        verify(exactly = 1) { settings.toggleAllowDirect(true) }
    }

    private fun checkLocationsAndNavigation(
        app: Application,
        locations: UrnetworkLocationsViewModel,
        germany: UrnetworkSdkBridge.LocationToken,
        query: MutableStateFlow<String>,
        trafficOpens: () -> Int,
        backs: () -> Int,
    ) {
        val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex))
        val traffic = app.getString(R.string.urnetwork_shared_traffic_title)
        scroll.performScrollToNode(hasText(traffic))
        rule.onNodeWithText(traffic).performClick()
        rule.runOnIdle { assertEquals(1, trafficOpens()) }
        scroll.performScrollToNode(hasSetTextAction())
        rule.onNode(hasSetTextAction()).performTextReplacement("Berlin")
        rule.runOnIdle { assertEquals("Berlin", query.value) }
        rule.onNode(hasSetTextAction()).performTextReplacement("")
        val auto = app.getString(R.string.urnetwork_location_best_available)
        scroll.performScrollToNode(hasText(auto))
        rule.onNodeWithText(auto).assertIsSelected().performClick()
        verify(exactly = 1) { locations.selectLocation(null) }
        scroll.performScrollToNode(hasText("Germany"))
        rule.onNodeWithText("Germany").performClick()
        verify(exactly = 1) { locations.selectLocation(germany) }
        rule.onNodeWithTag("urnetwork_back")
            .assertContentDescriptionEquals(app.getString(R.string.settings_back)).performClick()
        rule.runOnIdle { assertEquals(1, backs()) }
    }
}
