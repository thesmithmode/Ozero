package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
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
import ru.ozero.app.ui.theme.OzeroTheme
import ru.ozero.enginefptn.FptnBypassMethod
import ru.ozero.enginefptn.FptnConfig

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w400dp-h900dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class FptnDraftRecompositionTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun sniDraftTracksSavedDomainButSurvivesUnrelatedChanges() {
        val state = MutableStateFlow(FptnSettingsUiState(bypassMethod = FptnBypassMethod.SNI, sniDomain = "old.example"))
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true) { every { uiState } returns state }
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        compose.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_field").performScrollTo().performTextReplacement("draft.example")
        compose.runOnIdle { state.value = state.value.copy(reconnectOnIpChange = true) }
        compose.onNodeWithTag("fptn_sni_field").assertTextContains("draft.example")
        compose.runOnIdle { state.value = state.value.copy(sniDomain = "external.example") }
        compose.onNodeWithTag("fptn_sni_field").assertTextContains("external.example")
        compose.onNodeWithTag("fptn_sni_field").performTextReplacement("  next.example  ")
        compose.onNodeWithTag("fptn_sni_save").performScrollTo().performClick()
        verify(exactly = 1) { model.onSniDomainChange("next.example") }
    }

    @Test
    fun sniActionsUseReplacementViewModelAfterRecomposition() {
        val state = MutableStateFlow(FptnSettingsUiState(bypassMethod = FptnBypassMethod.SNI, sniDomain = "old.example"))
        val first = mockk<FptnEngineSettingsViewModel>(relaxed = true) { every { uiState } returns state }
        val second = mockk<FptnEngineSettingsViewModel>(relaxed = true) { every { uiState } returns state }
        val model = mutableStateOf(first)
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model.value) } }
        compose.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        compose.runOnIdle { model.value = second }
        compose.onNodeWithTag("fptn_sni_field").performScrollTo().performTextReplacement("new.example")
        compose.onNodeWithTag("fptn_sni_save").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_reset").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_field").assertTextContains(FptnConfig.DEFAULT_SNI_DOMAIN)
        verify(exactly = 0) { first.onSniDomainChange(any()) }
        verify(exactly = 1) { second.onSniDomainChange("new.example") }
        verify(exactly = 1) { second.onSniDomainChange(FptnConfig.DEFAULT_SNI_DOMAIN) }
    }
}
