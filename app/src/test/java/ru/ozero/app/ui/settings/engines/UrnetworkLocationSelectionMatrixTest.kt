package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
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
class UrnetworkLocationSelectionMatrixTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun locationSelectionsMatchCoordinatesAcrossGroups() {
        val provider = FakeLocationToken("US", "West", "Seattle")
        val country = FakeLocationToken("DE")
        val region = FakeLocationToken("DE", "Shared")
        val city = FakeLocationToken("DE", "Shared", "Shared")
        fun item(token: FakeLocationToken, name: String) =
            UrnetworkLocationItem(token, name, name, token.countryCode.orEmpty(), "", 1)
        val ready = UrnetworkSettingsUiState.Ready(
            countries = listOf(item(country, "Country"), item(FakeLocationToken("FR"), "Other country")),
            regions = listOf(item(region, "Region"), item(FakeLocationToken("DE", "Other"), "Other region")),
            cities = listOf(item(city, "City"), item(FakeLocationToken("DE", "Shared", "Other"), "Other city")),
            bestMatches = listOf(
                item(provider, "Provider"), item(FakeLocationToken("US", "East", "Boston"), "Other provider"),
            ),
            selectedLocation = null,
            providePaused = false,
        )
        val state = MutableStateFlow<UrnetworkSettingsUiState>(ready)
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(0L)
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }

        val best = ApplicationProvider.getApplicationContext<Application>()
            .getString(R.string.urnetwork_location_best_available)
        val rows = listOf(
            best, "Provider", "Other provider", "Country", "Other country",
            "Region", "Other region", "City", "Other city",
        )
        val cases = listOf(
            null to best,
            FakeLocationToken(null, bestAvailable = true) to best,
            provider.copy() to "Provider",
            country.copy() to "Country",
            region.copy() to "Region",
            city.copy() to "City",
        )
        cases.forEach { (selection, expected) ->
            rule.runOnIdle { state.value = ready.copy(selectedLocation = selection) }
            rows.forEach { name ->
                rule.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(name))
                val row = rule.onNodeWithText(name)
                if (name == expected) row.assertIsSelected() else row.assertIsNotSelected()
            }
        }
    }
}
