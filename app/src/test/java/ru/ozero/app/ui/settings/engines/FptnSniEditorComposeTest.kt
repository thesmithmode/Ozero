package ru.ozero.app.ui.settings.engines

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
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
class FptnSniEditorComposeTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun blankDraftIsNotSavedAndResetRestoresDefault() {
        val state = MutableStateFlow(
            FptnSettingsUiState(bypassMethod = FptnBypassMethod.SNI, sniDomain = "old.example"),
        )
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
        }
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        compose.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_field").performScrollTo().performTextReplacement("   ")
        compose.onNodeWithTag("fptn_sni_save").performScrollTo().performClick()
        verify(exactly = 0) { model.onSniDomainChange(any()) }

        compose.onNodeWithTag("fptn_sni_reset").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_field").assertTextContains(FptnConfig.DEFAULT_SNI_DOMAIN)
        verify(exactly = 1) { model.onSniDomainChange(FptnConfig.DEFAULT_SNI_DOMAIN) }
    }

    @Test
    fun sniEditorOnlyAppearsForMethodsThatUseSni() {
        val state = MutableStateFlow(FptnSettingsUiState(bypassMethod = FptnBypassMethod.OBFUSCATION))
        val model = mockk<FptnEngineSettingsViewModel>(relaxed = true) {
            every { uiState } returns state
        }
        compose.setContent { OzeroTheme { FptnEngineSettingsScreen(onBack = {}, viewModel = model) } }
        compose.onNodeWithTag("fptn_bypass_card").performScrollTo().performClick()
        compose.onNodeWithTag("fptn_sni_field").assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(bypassMethod = FptnBypassMethod.SNI) }
        compose.onNodeWithTag("fptn_sni_field").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("fptn_sni_field").assertTextContains(FptnConfig.DEFAULT_SNI_DOMAIN)
    }
}
