package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w600dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkLocationActionsComposeTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun searchAndLocationActionsReachTheViewModelWithTheirOriginalTokens() {
        val country = FakeLocationToken("DE")
        val region = FakeLocationToken("DE", "Bavaria")
        val city = FakeLocationToken("DE", "Bavaria", "Munich")
        val provider = FakeLocationToken("US", "West", "Seattle")
        fun item(token: FakeLocationToken, name: String) =
            UrnetworkLocationItem(token, name, name, token.countryCode.orEmpty(), "", 1)
        val ready = UrnetworkSettingsUiState.Ready(
            countries = listOf(item(country, "Germany")),
            regions = listOf(item(region, "Bavaria")),
            cities = listOf(item(city, "Munich")),
            bestMatches = listOf(item(provider, "Seattle provider")),
            selectedLocation = city,
            providePaused = false,
        )
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { locations.uiState } returns MutableStateFlow(ready)
        every { locations.searchQuery } returns MutableStateFlow("")
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(0L)
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val best = app.getString(R.string.urnetwork_location_best_available)
        val hint = app.getString(R.string.urnetwork_search_hint)
        listOf(best, "Seattle provider", "Germany", "Bavaria", "Munich").forEach { name ->
            rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
            rule.onNodeWithText(name).performClick()
        }
        verify(exactly = 1) { locations.selectLocation(null) }
        verify(exactly = 1) { locations.selectLocation(provider) }
        verify(exactly = 1) { locations.selectLocation(country) }
        verify(exactly = 1) { locations.selectLocation(region) }
        verify(exactly = 1) { locations.selectLocation(city) }

        rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(hint))
        rule.onNodeWithText(hint).performTextInput("Mun")
        verify { locations.setSearchQuery("Mun") }
    }
}
