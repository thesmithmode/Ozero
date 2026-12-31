package ru.ozero.app.ui

import android.app.Application
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import ru.ozero.app.ui.settings.engines.UrnetworkLocationsViewModel
import ru.ozero.app.ui.settings.engines.UrnetworkSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "en-w600dp-h1600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UrnetworkOfflineSettingsContinuityTest {
    @get:Rule val rule = createComposeRule()

    @Test
    fun settingsChosenOfflineRemainSelectedAcrossConnectionChanges() {
        val network = MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        val mode = MutableStateFlow(UrnetworkWindowType.AUTO)
        val state = MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.NotConnected)
        val settings = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        every { settings.insufficientBalance } returns MutableStateFlow(false)
        every { settings.windowType } returns mode
        every { settings.fixedIpSize } returns MutableStateFlow(false)
        every { settings.allowDirect } returns MutableStateFlow(false)
        every { settings.provideNetworkMode } returns network
        every { settings.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settings.sharedTrafficBytes } returns MutableStateFlow(0L)
        every { settings.selectProvideNetworkMode(any()) } answers { network.value = firstArg() }
        every { settings.selectWindowType(any()) } answers { mode.value = firstArg() }
        val locations = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        every { locations.uiState } returns state
        every { locations.searchQuery } returns MutableStateFlow("")
        rule.setContent { OzeroTheme { UrnetworkEngineSettingsScreen({}, {}, settings, locations) } }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val connectFirst = app.getString(R.string.urnetwork_location_connect_first)
        val best = app.getString(R.string.urnetwork_location_best_available)
        val all = app.getString(R.string.urnetwork_provide_network_mode_all)
        val speed = app.getString(R.string.urnetwork_mode_speed)
        rule.onNodeWithText(connectFirst).assertExists()
        rule.onNodeWithText(best).assertDoesNotExist()
        rule.onNodeWithText(all).performClick().assertIsSelected()
        rule.onNodeWithText(speed).performClick().assertIsSelected()
        verify(exactly = 1) { settings.selectProvideNetworkMode(UrnetworkProvideNetworkMode.ALL) }
        verify(exactly = 1) { settings.selectWindowType(UrnetworkWindowType.SPEED) }

        rule.runOnIdle {
            state.value = UrnetworkSettingsUiState.Ready(
                emptyList(), emptyList(), emptyList(), emptyList(), null, false,
            )
        }
        rule.onNodeWithText(connectFirst).assertDoesNotExist()
        rule.onNodeWithText(all).assertIsSelected()
        rule.onNodeWithText(speed).assertIsSelected()
        rule.onNodeWithText(best).assertIsSelected()
        rule.runOnIdle { state.value = UrnetworkSettingsUiState.NotConnected }
        rule.onNodeWithText(connectFirst).assertExists()
        rule.onNodeWithText(best).assertDoesNotExist()
        rule.onNodeWithText(all).assertIsSelected()
        rule.onNodeWithText(speed).assertIsSelected()
        verify(exactly = 0) { locations.selectLocation(any()) }
    }
}
