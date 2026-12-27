package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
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
import ru.ozero.enginescore.EngineConfig
import ru.ozero.enginescore.settings.ByeDpiUiSettings
import ru.ozero.enginescore.settings.GfVpnOptions
import ru.ozero.enginescore.settings.SettingsModel
import kotlin.test.assertEquals

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class EngineSettingsScreenBranchMatrixTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `ByeDPI screen matrix executes loading UI and command branches plus DNS and save actions`() {
        val state = MutableStateFlow<ByeDpiSettingsUiState>(ByeDpiSettingsUiState.Loading)
        val viewModel = mockk<ByeDpiEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
        }
        var strategyOpens = 0
        composeRule.setContent {
            OzeroTheme {
                ByeDpiEngineSettingsScreen(
                    onBack = {}, onOpenStrategyTest = { strategyOpens++ }, viewModel = viewModel,
                )
            }
        }
        composeRule.onNodeWithTag("byedpi_settings").assertIsDisplayed()

        val defaultArgs = EngineConfig.ByeDpi().args
        val cleanUi = ByeDpiSettingsUiState.Content(
            args = defaultArgs,
            savedArgs = null,
            defaultArgs = defaultArgs,
            defaultAccepted = true,
            dnsText = "",
            savedDnsText = "",
            useUiMode = true,
            savedUseUiMode = true,
            uiSettings = ByeDpiUiSettings.DEFAULT,
            savedUiSettings = ByeDpiUiSettings.DEFAULT,
        )
        composeRule.runOnIdle { state.value = cleanUi }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("byedpi_mode_ui_segment").assertIsDisplayed()
        composeRule.onNodeWithTag("byedpi_mode_cmd_segment").assertIsDisplayed()
        composeRule.onAllNodesWithTag("byedpi_args_field").assertCountEquals(0)
        composeRule.onNodeWithTag("byedpi_save_btn").assertIsNotEnabled()
        composeRule.onNodeWithTag("byedpi_reset_btn").assertIsNotEnabled()

        composeRule.onNodeWithTag("byedpi_mode_cmd_segment").performClick()
        verify { viewModel.onToggleUiMode(false) }
        composeRule.runOnIdle {
            state.value = cleanUi.copy(
                useUiMode = false,
                args = "--split 2",
                savedArgs = "--split 1",
                dnsText = "1.1.1.1",
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("byedpi_args_field").assertIsDisplayed()
        composeRule.onNodeWithTag("byedpi_save_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("byedpi_reset_btn").assertIsDisplayed()
        composeRule.onNodeWithTag("byedpi_dns_field").assertIsDisplayed()
        composeRule.onNodeWithTag("byedpi_args_field").performTextReplacement("--split 3")
        verify { viewModel.onArgsChange("--split 3") }
        composeRule.onNodeWithTag("byedpi_dns_field").performTextReplacement("9.9.9.9")
        verify { viewModel.onDnsChange("9.9.9.9") }
        composeRule.onNodeWithTag("byedpi_open_strategy_test_btn").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(1, strategyOpens) }
        composeRule.onNodeWithTag("byedpi_save_btn").performScrollTo().performClick()
        verify { viewModel.onSave() }
        composeRule.onNodeWithTag("byedpi_reset_btn").performScrollTo().performClick()
        verify { viewModel.onResetToDefault() }
        composeRule.onNodeWithTag("byedpi_dns_preset_auto").performScrollTo().performClick()
        verify { viewModel.onDnsPreset(emptyList()) }
    }

    @Test
    fun `GFVPN overview advanced options and editability matrix follows tunnel state`() {
        val model = MutableStateFlow(SettingsModel.DEFAULT.copy(gfVpnOptions = GfVpnOptions.DEFAULT))
        val editableFlow = MutableStateFlow(false)
        val viewModel = mockk<GfVpnSettingsViewModel>(relaxed = true) {
            every { settings } returns model
            every { editable } returns editableFlow
        }
        val splitTunnelCalls = mutableListOf<Int>()
        composeRule.setContent {
            OzeroTheme {
                GfVpnSettingsScreen(
                    onBack = {},
                    onOpenSplitTunnel = { splitTunnelCalls += 1 },
                    viewModel = viewModel,
                )
            }
        }
        composeRule.onNodeWithText(composeRule.activityString(R.string.gfvpn_disconnect_to_edit)).assertIsDisplayed()
        composeRule.onNodeWithText(
            composeRule.activityString(R.string.settings_split_tunnel_title),
        ).assertIsNotEnabled()
        composeRule.runOnIdle { editableFlow.value = true }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(composeRule.activityString(R.string.settings_split_tunnel_title)).performClick()
        assertEquals(1, splitTunnelCalls.size)
        composeRule.onNodeWithText(composeRule.activityString(R.string.gfvpn_performance)).performClick()
        verify { viewModel.updateOptions(any()) }
        composeRule.runOnIdle { editableFlow.value = false }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(
            composeRule.activityString(R.string.gfvpn_advanced_title),
        ).performClick()
        composeRule.onNodeWithText(composeRule.activityString(R.string.gfvpn_trust_warning)).assertIsDisplayed()
        composeRule.onAllNodesWithText(composeRule.activityString(R.string.gfvpn_managed_options)).assertCountEquals(0)

        composeRule.runOnIdle {
            model.value = SettingsModel.DEFAULT.copy(
                gfVpnOptions = GfVpnOptions.DEFAULT.copy(serverSelection = "whitelist-ru"),
            )
            editableFlow.value = true
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(composeRule.activityString(R.string.gfvpn_managed_options)).assertIsDisplayed()
        composeRule
            .onAllNodesWithText(composeRule.activityString(R.string.gfvpn_disconnect_to_edit))
            .assertCountEquals(0)
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.activityString(id: Int): String =
        androidx.test.core.app.ApplicationProvider.getApplicationContext<Application>().getString(id)
}
