package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.ozero.app.R
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsScreen
import ru.ozero.app.ui.settings.engines.singbox.SingboxEngineSettingsViewModel
import ru.ozero.app.ui.settings.engines.singbox.SingboxSettingsUiState
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.app.urnetwork.UrnetworkBalanceState
import ru.ozero.engineurnetwork.UrnetworkProvideNetworkMode
import ru.ozero.engineurnetwork.UrnetworkWindowType
import ru.ozero.singboxroom.entity.SubscriptionGroup

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w420dp-h1100dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineSettingsWrapperComposeMatrixTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `urnetwork wrapper transitions through loading empty ready and balance error states`() {
        val settingsVm = mockk<UrnetworkEngineSettingsViewModel>(relaxed = true)
        val locationsVm = mockk<UrnetworkLocationsViewModel>(relaxed = true)
        val locationState = MutableStateFlow<UrnetworkSettingsUiState>(UrnetworkSettingsUiState.Loading)
        val insufficientBalance = MutableStateFlow(false)
        every { locationsVm.uiState } returns locationState
        every { locationsVm.searchQuery } returns MutableStateFlow("")
        every { settingsVm.insufficientBalance } returns insufficientBalance
        every { settingsVm.windowType } returns MutableStateFlow(UrnetworkWindowType.AUTO)
        every { settingsVm.fixedIpSize } returns MutableStateFlow(false)
        every { settingsVm.allowDirect } returns MutableStateFlow(true)
        every { settingsVm.provideNetworkMode } returns MutableStateFlow(UrnetworkProvideNetworkMode.WIFI)
        every { settingsVm.balanceState } returns MutableStateFlow(UrnetworkBalanceState.INITIAL)
        every { settingsVm.sharedTrafficBytes } returns MutableStateFlow(0L)

        val sharedTrafficCalls = mutableListOf<Int>()
        composeRule.setContent {
            OzeroTheme {
                UrnetworkEngineSettingsScreen(
                    onBack = {},
                    onOpenSharedTraffic = { sharedTrafficCalls += 1 },
                    settingsVm = settingsVm,
                    locationsVm = locationsVm,
                )
            }
        }
        composeRule.onNodeWithTag("urnetwork_settings").assertIsDisplayed()

        val app = ApplicationProvider.getApplicationContext<Application>()
        val connectFirst = app.getString(R.string.urnetwork_location_connect_first)
        composeRule.onAllNodesWithText(connectFirst).assertCountEquals(0)
        val sharedTraffic = app.getString(R.string.urnetwork_shared_traffic_title)
        composeRule.runOnIdle { locationState.value = UrnetworkSettingsUiState.NotConnected }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(connectFirst).assertIsDisplayed()
        composeRule.onNodeWithText(sharedTraffic).performClick()
        assertEquals(1, sharedTrafficCalls.size)

        composeRule.runOnIdle {
            locationState.value = UrnetworkSettingsUiState.Ready(
                countries = emptyList(),
                regions = emptyList(),
                cities = emptyList(),
                bestMatches = emptyList(),
                selectedLocation = null,
                providePaused = false,
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(app.getString(R.string.urnetwork_location_best_available)).assertIsDisplayed()
        composeRule.onAllNodesWithText(connectFirst).assertCountEquals(0)
        composeRule.onNodeWithText(sharedTraffic).performClick()
        assertEquals(2, sharedTrafficCalls.size)

        composeRule.runOnIdle { insufficientBalance.value = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertIsDisplayed()
        composeRule.runOnIdle { locationState.value = UrnetworkSettingsUiState.NotConnected }
        composeRule.onNodeWithText(connectFirst).assertIsDisplayed()
        composeRule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertIsDisplayed()
        composeRule.runOnIdle { insufficientBalance.value = false }
        composeRule.onNodeWithTag("urnetwork_insufficient_balance_banner").assertDoesNotExist()
        composeRule.onNodeWithText(connectFirst).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w720dp-h1100dp")
    fun `singbox wrapper transitions through empty grouped error and add dialog states`() {
        val viewModel = mockk<SingboxEngineSettingsViewModel>(relaxed = true)
        val chainModel = singboxChainTestViewModel()
        val state = MutableStateFlow(SingboxSettingsUiState())
        every { viewModel.state } returns state
        val dialogRequests = mutableListOf<Boolean>()
        every { viewModel.onShowAddMenu(any()) } answers {
            state.value = state.value.copy(showAddMenu = firstArg())
        }
        every { viewModel.onAddGroupDialog(any()) } answers {
            val show = firstArg<Boolean>()
            dialogRequests += show
            if (!show) state.value = state.value.copy(showAddGroupDialog = false, addGroupError = null)
        }
        var advancedCalls = 0
        composeRule.setContent {
            OzeroTheme {
                SingboxEngineSettingsScreen(
                    onBack = {},
                    onOpenAdvanced = { advancedCalls += 1 },
                    viewModel = viewModel,
                    chainViewModel = chainModel,
                )
            }
        }
        val app = ApplicationProvider.getApplicationContext<Application>()
        val addButton = composeRule.onNodeWithTag("singbox_add_button")
        composeRule.onNodeWithTag("singbox_ping_all_button").assertIsNotEnabled()
        addButton.assertIsDisplayed().performClick()
        composeRule.onNodeWithText(app.getString(R.string.singbox_add_menu_subscription)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.singbox_add_menu_subscription)).performClick()
        composeRule.onNodeWithText(app.getString(R.string.singbox_add_menu_subscription)).assertDoesNotExist()
        composeRule.runOnIdle {
            assertEquals(listOf(true), dialogRequests)
            state.value = state.value.copy(showAddGroupDialog = dialogRequests.single())
        }
        composeRule.onNodeWithTag("singbox_add_group_name").assertIsDisplayed()

        composeRule.runOnIdle {
            state.value = state.value.copy(addGroupError = "invalid_url")
        }
        val invalidUrl = app.getString(R.string.singbox_refresh_error_invalid_url)
        composeRule.onNodeWithText(invalidUrl).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.singbox_cancel)).performClick()
        composeRule.onNodeWithTag("singbox_add_group_name").assertDoesNotExist()
        assertEquals(listOf(true, false), dialogRequests)
        composeRule.runOnIdle {
            state.value = state.value.copy(
                addGroupError = null,
                groups = listOf(SubscriptionGroup(id = 9, name = "Matrix group", lastRefreshErrorCode = "invalid_url")),
                expandedGroupId = 9,
                groupRefreshErrors = mapOf(9L to "invalid_url"),
            )
        }
        composeRule.onNodeWithText("Matrix group").assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.singbox_group_status_error, invalidUrl)).assertIsDisplayed()
        composeRule.onNodeWithText(app.getString(R.string.singbox_refresh_error, invalidUrl)).assertIsDisplayed()
        composeRule.onNodeWithTag("singbox_more_button").performClick()
        composeRule.onNodeWithTag("singbox_advanced_settings_button").performClick()
        assertEquals(1, advancedCalls)
    }
}
