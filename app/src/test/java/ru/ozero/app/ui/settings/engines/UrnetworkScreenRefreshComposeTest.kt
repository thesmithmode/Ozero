package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.ui.utils.formatBytes
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w600dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkScreenRefreshComposeTest {
    @get:Rule val rule = createComposeRule()

    private val state = MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.Loading)
    private val balance = MutableStateFlow(UrnetworkBalanceState.INITIAL)
    private val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
    private val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)

    private fun showScreen(
        traffic: MutableStateFlow<Long> = MutableStateFlow(0L),
        openTraffic: () -> Unit = {},
    ) {
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        every { settings.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settings.balanceState } returns balance
        every { settings.sharedTrafficBytes } returns traffic
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, openTraffic, settings, locations) } }
    }

    @Test
    fun refreshedCatalogReplacesOldLocationAndDispatchesNewToken() {
        val old = FakeLocationToken("DE")
        val fresh = FakeLocationToken("FR")
        fun ready(token: FakeLocationToken, name: String) = UrnetworkSettingsUiState.Ready(
            countries = listOf(UrnetworkLocationItem(token, name, name, token.countryCode.orEmpty(), "", 1)),
            regions = emptyList(), cities = emptyList(), bestMatches = emptyList(),
            selectedLocation = null, providePaused = false,
        )
        state.value = ready(old, "Old location")
        showScreen()
        rule.onNodeWithText("Old location").assertExists()
        rule.runOnIdle { state.value = UrnetworkSettingsUiState.Loading }
        rule.onNodeWithText("Old location").assertDoesNotExist()
        rule.runOnIdle { state.value = ready(fresh, "New location") }
        rule.onNodeWithText("Old location").assertDoesNotExist()
        rule.onNodeWithText("New location").performClick()
        verify(exactly = 1) { locations.selectLocation(fresh) }
        verify(exactly = 0) { locations.selectLocation(old) }
    }

    @Test
    fun balanceRecoveryDuringLoadingShowsCurrentStateAfterReconnect() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val error = app.getString(R.string.urnetwork_balance_error, "offline")
        val empty = app.getString(R.string.urnetwork_balance_empty)
        state.value = UrnetworkSettingsUiState.NotConnected
        balance.value = UrnetworkBalanceState(null, isLoading = false, lastError = "offline")
        showScreen()
        rule.onNodeWithText(error).assertExists()
        rule.runOnIdle {
            state.value = UrnetworkSettingsUiState.Loading
            balance.value = UrnetworkBalanceState.INITIAL
        }
        rule.onNodeWithText(error).assertDoesNotExist()
        rule.runOnIdle {
            state.value = UrnetworkSettingsUiState.Ready(
                emptyList(), emptyList(), emptyList(), emptyList(), null, false,
            )
        }
        rule.onNodeWithText(error).assertDoesNotExist()
        rule.onNodeWithText(empty).assertExists()
    }

    @Test
    fun settingsTrafficSummaryUpdatesWhenSampleReturnsToZero() {
        state.value = UrnetworkSettingsUiState.Ready(emptyList(), emptyList(), emptyList(), emptyList(), null, false)
        val bytes = MutableStateFlow(8192L)
        var opens = 0
        showScreen(bytes) { opens++ }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val traffic = app.getString(R.string.urnetwork_shared_traffic_title)
        rule.onNodeWithText(formatBytes(8192L)).assertExists()
        rule.runOnIdle { bytes.value = 0L }
        rule.onNodeWithText(formatBytes(8192L)).assertDoesNotExist()
        rule.onNodeWithText(formatBytes(0L)).assertExists()
        rule.onNodeWithText(traffic).performClick()
        rule.runOnIdle { assertEquals(1, opens) }
    }
}
