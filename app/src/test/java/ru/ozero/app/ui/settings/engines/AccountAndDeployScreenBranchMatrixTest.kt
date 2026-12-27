package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import io.mockk.coVerify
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
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginefptn.FptnServer
import ru.ozero.enginefptn.FptnTokenData
import ru.ozero.enginemasque.MasqueTransport

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccountAndDeployScreenBranchMatrixTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun `FPTN token, server, bypass and experimental branches respond to user actions`() {
        val server = FptnServer("Test node", "vpn.example", 443, "fingerprint", "US")
        val state = MutableStateFlow(
            FptnSettingsUiState(
                savedToken = "invalid token",
                tokenInvalid = true,
                tokenData = FptnTokenData(1, "user", "secret", listOf(server)),
                selectedServerName = "Test node",
                autoSelect = false,
                bypassMethod = FptnBypassMethod.SNI,
                sniDomain = "example.org",
            ),
        )
        val viewModel = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
        }
        composeRule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = viewModel) } }

        composeRule.onNodeWithTag("fptn_token_field").assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.fptn_token_invalid)).assertIsDisplayed()
        composeRule.onNodeWithTag("fptn_token_save").performClick()
        coVerify(exactly = 0) { viewModel.onTokenSave(any()) }

        composeRule.onNodeWithTag("fptn_server_list").performScrollTo().performClick()
        composeRule.onNodeWithTag("fptn_server_Test node").assertIsDisplayed()
        composeRule.onNodeWithTag("fptn_server_Test node").performClick()
        verify { viewModel.onServerSelect("Test node") }

        composeRule.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        composeRule.onNodeWithTag("fptn_sni_field").assertIsDisplayed()
        composeRule.onNodeWithTag("fptn_sni_field").performTextClearance()
        composeRule.onNodeWithTag("fptn_sni_field").performTextInput("  changed.example  ")
        composeRule.onNodeWithTag("fptn_sni_save").performClick()
        verify { viewModel.onSniDomainChange("changed.example") }
        composeRule.onNodeWithTag("fptn_close").performClick()

        val experimental = composeRule.onNodeWithTag("fptn_experimental_button")
        experimental.performScrollTo().performClick()
        val network = composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("fptn_exp_reconnect_network")))
        val ip = composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("fptn_exp_reconnect_ip")))
        val reset = composeRule.onNode(isToggleable() and hasAnyAncestor(hasTestTag("fptn_exp_reset_server")))
        network.assertIsOn().performClick()
        reset.assertIsOn().performClick()
        network.assertIsOff()
        reset.assertIsOff()
        composeRule.onNodeWithTag("fptn_exp_cancel").performClick()
        verify(exactly = 0) { viewModel.onReconnectNetworkChange(any()) }
        verify(exactly = 0) { viewModel.onResetServerChange(any()) }

        experimental.performClick()
        network.assertIsOn()
        reset.assertIsOn()
        ip.assertIsOff().performClick()
        ip.assertIsOn()
        composeRule.onNodeWithTag("fptn_exp_save").performClick()
        verify { viewModel.onReconnectIpChange(true) }
        verify { viewModel.onReconnectNetworkChange(true) }
        verify { viewModel.onMaxAttemptsChange(5) }
        verify { viewModel.onPauseSecondsChange(2) }
        verify { viewModel.onResetServerChange(true) }

        composeRule.runOnIdle { state.value = FptnSettingsUiState() }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("fptn_no_token").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("fptn_server_list").assertHasNoClickAction()
        composeRule.onAllNodesWithTag("fptn_server_auto").assertCountEquals(0)
    }

    @Test
    fun `FPTN bypass sheet switches between obfuscation and reality variants`() {
        val state = MutableStateFlow(FptnSettingsUiState(bypassMethod = FptnBypassMethod.SNI))
        val viewModel = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
            every { onBypassMethodChange(any()) } answers {
                state.value = state.value.copy(bypassMethod = firstArg())
            }
        }
        composeRule.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = viewModel) } }
        composeRule.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        composeRule.onNodeWithTag("fptn_sni_field").assertIsDisplayed()
        composeRule.onNodeWithTag("fptn_bypass_obfuscation").performClick()
        verify(exactly = 1) { viewModel.onBypassMethodChange(FptnBypassMethod.OBFUSCATION) }
        composeRule.onAllNodesWithTag("fptn_sni_field").assertCountEquals(0)
        composeRule.onNodeWithTag("fptn_bypass_reality").performClick()
        verify(exactly = 1) { viewModel.onBypassMethodChange(FptnBypassMethod.DEFAULT_REALITY) }
        composeRule.onNodeWithText(composeRule.appString(R.string.fptn_bypass_reality_warning))
            .performScrollTo().assertIsDisplayed()
        val variant = FptnBypassMethod.SNI_REALITY_YANDEX_26_4
        composeRule.onNodeWithTag("fptn_bypass_reality_${variant.name.lowercase()}")
            .performScrollTo().performClick().assertIsSelected()
        verify(exactly = 1) { viewModel.onBypassMethodChange(variant) }
        composeRule.onNodeWithTag("fptn_close").performScrollTo().performClick()
        composeRule.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        composeRule.onNodeWithTag("fptn_bypass_reality_${variant.name.lowercase()}")
            .performScrollTo().assertIsSelected()
        composeRule.onNodeWithTag("fptn_close").performScrollTo().performClick()
    }

    @Test
    fun `MASQUE registration clear busy error and transport branches are rendered and actionable`() {
        val stateFlow = MutableStateFlow(MasqueSettingsUiState())
        val viewModel = mockk<MasqueSettingsViewModel>(relaxed = true) {
            every { state } returns stateFlow
        }
        composeRule.setContent { OzeroTheme { MasqueSettingsScreen(onBack = {}, viewModel = viewModel) } }
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_register)).assertIsNotEnabled()

        composeRule.runOnIdle { stateFlow.value = MasqueSettingsUiState(loaded = true) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_not_registered)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_register)).performClick()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_consent)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_cancel)).performClick()
        verify(exactly = 0) { viewModel.register() }
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_register)).performClick()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_accept)).performClick()
        verify { viewModel.register() }

        composeRule.runOnIdle { stateFlow.value = MasqueSettingsUiState(loaded = true, busy = true) }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_working)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_register)).assertIsNotEnabled()

        composeRule.runOnIdle {
            stateFlow.value = MasqueSettingsUiState(loaded = true, registered = true, error = true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_registered)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_error)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_clear)).performClick()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_clear_warning)).assertIsDisplayed()
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_cancel)).performClick()
        verify(exactly = 0) { viewModel.clear() }
        composeRule.onNodeWithText(composeRule.appString(R.string.masque_clear)).performClick()
        composeRule.onNode(
            hasText(composeRule.appString(R.string.masque_clear)) and hasClickAction() and hasAnyAncestor(isDialog()),
        ).performClick()
        verify { viewModel.clear() }

        composeRule.runOnIdle {
            stateFlow.value = MasqueSettingsUiState(loaded = true, transport = MasqueTransport.AUTO, autoEnabled = true)
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("HTTP/2").performClick()
        verify { viewModel.selectTransport(MasqueTransport.H2) }
    }

    private fun androidx.compose.ui.test.junit4.ComposeContentTestRule.appString(id: Int): String =
        ApplicationProvider.getApplicationContext<Application>().getString(id)
}
